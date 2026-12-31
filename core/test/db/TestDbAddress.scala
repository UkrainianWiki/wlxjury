package db

import com.dimafeng.testcontainers.MariaDBContainer
import org.testcontainers.DockerClientFactory

import java.sql.DriverManager
import scala.jdk.CollectionConverters._
import scala.util.{Try, Using}

/** The address the tests connect to a MariaDB container at: the container's own address on
  * Docker's network (`<bridge ip>:3306`) where the host reaches it, else Testcontainers'
  * `localhost:<mapped port>`, which goes through Docker's userland proxy (`docker-proxy`).
  * The direct address saved about 25 s of a 3-fork full run and the proxy's 90-130 CPU s
  * (docs/plans/2026-11-30-test-framework-evaluation.md §12, "Run levers (2026-12-17)", (a)).
  *
  * Only on Linux with a Docker on a local Unix socket, and only once a probe has connected to
  * that address and found this container's server there (its `@@hostname`); otherwise the
  * mapped port. Docker Desktop (macOS, Windows, Linux), rootless Docker or Podman and a remote
  * `DOCKER_HOST` or Testcontainers Cloud keep their containers out of the host's reach: the
  * probe is skipped (not Linux, not a Unix socket) or fails, and the tests use the mapped port.
  *
  * `-Dwlxjury.test.db-direct`: `auto` (the default) as above; `false` always the mapped port;
  * `true` the direct address or a failed start that says why (to check a host or CI takes it).
  * Every container of the tests takes its URL here (the shared test database, the Gatling
  * fixture, QueryPlanSpec's and SchemaBaselineSpec's), and prints one line saying which.
  * Test-only: production connects to its own server as configured.
  */
object TestDbAddress {

  val Property = "wlxjury.test.db-direct"

  /** MariaDB's port inside the container (Testcontainers' MariaDBContainer.MARIADB_PORT). */
  val ServerPort = 3306

  /** How long the probe waits for the connection, and for the answer, in milliseconds. */
  private val ProbeConnectMs = 2000
  private val ProbeAnswerMs = 5000

  sealed abstract class Mode(val name: String)
  object Mode {
    case object Auto extends Mode("auto")
    case object Off extends Mode("false")
    case object Required extends Mode("true")

    def parse(value: Option[String]): Mode = value.map(_.trim.toLowerCase) match {
      case None | Some("") | Some("auto") => Auto
      case Some("false") | Some("off")    => Off
      case Some("true") | Some("on")      => Required
      case Some(other)                    =>
        throw new IllegalArgumentException(s"-D$Property=$other: expected auto (the default), true or false")
    }
  }

  lazy val mode: Mode = Mode.parse(sys.props.get(Property))

  /** What the choice needs to know of the container and its Docker. `dockerHost` is the Docker
    * endpoint's URI (`unix:///var/run/docker.sock`, `tcp://...`), None if unknown.
    */
  final case class Facts(mappedUrl: String, linux: Boolean, dockerHost: Option[String], bridgeIp: Option[String])

  /** The URL chosen, whether it is the direct one, and why. */
  final case class Choice(url: String, direct: Boolean, why: String) {
    def describe: String =
      if (direct) s"the container's own address (${authority(url)}; $why)"
      else s"the mapped port (${authority(url)}; $why)"
  }

  /** `jdbc:mariadb://localhost:32768/wlxjury?x=y` with `ip` and [[ServerPort]] as host and port. */
  def directUrl(mappedUrl: String, ip: String): String = {
    val prefix = "^jdbc:mariadb://[^/?]+".r
    require(prefix.findFirstIn(mappedUrl).isDefined, s"not a MariaDB JDBC URL: $mappedUrl")
    prefix.replaceFirstIn(mappedUrl, s"jdbc:mariadb://$ip:$ServerPort")
  }

  private def authority(url: String): String = "^jdbc:mariadb://([^/?]+)".r.findFirstMatchIn(url).fold(url)(_.group(1))

  /** The choice, with `probe` (the direct URL to Right, or Left the reason it failed) asked
    * only where the direct address may be reachable. Mode `true` fails where `auto` would
    * fall back.
    */
  def decide(mode: Mode, facts: Facts, probe: String => Either[String, Unit]): Choice = {
    def mapped(why: String) = Choice(facts.mappedUrl, direct = false, why)
    def unavailable(why: String) = mode match {
      case Mode.Required =>
        throw new IllegalStateException(
          s"-D$Property=true, but the container's own address can't be used: $why. Leave the " +
            s"property out (auto) or set it to false to connect through the mapped port")
      case _ => mapped(why)
    }
    if (mode == Mode.Off) mapped(s"-D$Property=false")
    else if (!facts.linux) unavailable("not Linux")
    else if (!facts.dockerHost.exists(_.startsWith("unix:")))
      unavailable(s"Docker not on a local Unix socket (${facts.dockerHost.getOrElse("unknown")})")
    else facts.bridgeIp match {
      case None     => unavailable("the container has no address on a Docker network")
      case Some(ip) =>
        val url = directUrl(facts.mappedUrl, ip)
        probe(url) match {
          case Right(()) => Choice(url, direct = true, if (mode == Mode.Required) s"-D$Property=true" else "probed")
          case Left(why) => unavailable(s"the probe of $ip:$ServerPort failed: $why")
        }
    }
  }

  /** The URL the tests connect to `container` at, once it has started; prints which, naming
    * the container by `what` ("the test database").
    */
  def jdbcUrl(what: String, container: MariaDBContainer): String = {
    val facts = Facts(
      mappedUrl = container.jdbcUrl,
      linux = sys.props.get("os.name").exists(_.toLowerCase.startsWith("linux")),
      dockerHost = Try(DockerClientFactory.instance().getTransportConfig.getDockerHost.toString).toOption,
      bridgeIp = bridgeIp(container)
    )
    val started = System.nanoTime()
    val choice = decide(mode, facts, probe(container))
    println(f"[test-db] $what at ${choice.describe}, chosen in ${(System.nanoTime() - started) / 1e6}%.0f ms")
    choice.url
  }

  /** The container's address on Docker's default bridge, else on its first network that gives one. */
  private def bridgeIp(container: MariaDBContainer): Option[String] =
    Try {
      val networks = container.containerInfo.getNetworkSettings.getNetworks.asScala
      val ordered = networks.get("bridge").toSeq ++ networks.filter(_._1 != "bridge").values
      ordered.map(_.getIpAddress).find(ip => ip != null && ip.nonEmpty)
    }.toOption.flatten

  /** Connects to `url` as the container's user and asks the server's host name, which must be
    * the container's: a server at that address that isn't this container's is a failure.
    */
  private def probe(container: MariaDBContainer)(url: String): Either[String, Unit] = {
    val withTimeouts =
      url + (if (url.contains("?")) "&" else "?") + s"connectTimeout=$ProbeConnectMs&socketTimeout=$ProbeAnswerMs"
    val expected = Option(container.containerInfo.getConfig.getHostName).getOrElse("")
    Try {
      Class.forName(container.driverClassName)
      Using.resource(DriverManager.getConnection(withTimeouts, container.username, container.password)) { c =>
        Using.resource(c.createStatement())(s =>
          Using.resource(s.executeQuery("SELECT @@hostname"))(r => if (r.next()) r.getString(1) else ""))
      }
    }.toEither.left.map(e =>
      e.getClass.getSimpleName + Option(e.getMessage).fold("")(m => ": " + m.linesIterator.nextOption().getOrElse("")))
      .flatMap { host =>
        if (host == expected) Right(()) else Left(s"another server answered (host $host, not $expected)")
      }
  }
}
