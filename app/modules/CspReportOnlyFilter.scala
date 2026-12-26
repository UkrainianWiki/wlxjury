package modules

import com.typesafe.config.ConfigFactory
import org.apache.pekko.util.ByteString
import play.api.Configuration
import play.api.libs.streams.Accumulator
import play.api.mvc.{EssentialAction, EssentialFilter, RequestHeader, Result}
import play.filters.csp.{CSPConfig, CSPProcessor, CSPResultProcessor}

import javax.inject.{Inject, Singleton}

/** A `Content-Security-Policy-Report-Only` header beside the enforced policy: the enforced one
  * (`play.filters.csp`, Play's [[play.filters.csp.CSPFilter]]) with the directives of
  * `wlxjury.headers.cspReportOnly` in place of its own. A browser reports what that stricter policy
  * would block (the `securitypolicyviolation` event, which the browser tests fail on) and blocks
  * nothing. With the key unset or empty the filter adds no header.
  *
  * The own-gallery plan's G-7 (docs/plans/2026-11-19-own-gallery-tiles.md, §3.10): one release
  * with `style-src` from this host (and one hash) reported only, then `'unsafe-inline'` leaves the
  * enforced `style-src`. No `report-to`: the release sends reports nowhere (no report endpoint,
  * which would be a POST without the CSRF token); the browser tests' listener sees each one.
  */
@Singleton
class CspReportOnlyFilter @Inject() (configuration: Configuration) extends EssentialFilter {

  private val processor: Option[CSPResultProcessor] =
    CspReportOnlyFilter.config(configuration).map(c => CSPResultProcessor(CSPProcessor(c)))

  override def apply(next: EssentialAction): EssentialAction =
    processor.fold(next) { p =>
      new EssentialAction {
        override def apply(request: RequestHeader): Accumulator[ByteString, Result] = p(next, request)
      }
    }
}

object CspReportOnlyFilter {
  val Key = "wlxjury.headers.cspReportOnly"

  /** The report-only policy's config: `play.filters.csp` with [[Key]]'s directives laid over its
    * own and `reportOnly` on; None without such directives.
    */
  def config(configuration: Configuration): Option[CSPConfig] =
    configuration.getOptional[Configuration](Key).filter(_.keys.nonEmpty).map { overrides =>
      val enforced = configuration.get[Configuration]("play.filters.csp")
      CSPConfig.fromUnprefixedConfiguration(
        Configuration(ConfigFactory.empty().withValue("directives", overrides.underlying.root))
          .withFallback(Configuration("reportOnly" -> true))
          .withFallback(enforced))
    }
}
