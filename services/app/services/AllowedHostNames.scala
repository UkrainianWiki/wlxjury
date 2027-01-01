package services

/** The host names of the setting `wlxjury.allowedHosts`: what the allowed-hosts filter lets in
  * (`modules.AllowedHosts`) and what a mailed link may point to ([[UserService.linkUrl]]).
  */
object AllowedHostNames {
  val Key = "wlxjury.allowedHosts"

  private val Label = "[a-z0-9]([a-z0-9-]*[a-z0-9])?"

  /** A host name, or a suffix of names of at least two labels (`.example.org`, not `.org`),
    * with an optional port, as Play's `HostMatcher` takes them. Not ".", which matches every
    * host, nor an IPv6 literal.
    */
  private val Pattern = s"""(?i)($Label(\\.$Label)*|\\.$Label(\\.$Label)+)(:[0-9]{1,5})?""".r

  /** A default port: browsers leave it out of the Host header, and Play's matcher then refuses
    * a pattern that names a port, so every request would be refused.
    */
  private val DefaultPort = """.*:(80|443)""".r

  /** The names in `value`, separated by commas and/or whitespace. */
  def parse(value: String): Seq[String] = {
    val hosts = value.split("[,\\s]+").toSeq.map(_.trim).filter(_.nonEmpty)
    val invalid = hosts.filterNot(Pattern.matches)
    if (invalid.nonEmpty)
      throw new IllegalArgumentException(
        s"$Key (WLXJURY_ALLOWED_HOSTS): not a host name, or a suffix of one label: ${invalid.mkString(", ")}")
    val defaultPorts = hosts.filter(DefaultPort.matches)
    if (defaultPorts.nonEmpty)
      throw new IllegalArgumentException(
        s"$Key (WLXJURY_ALLOWED_HOSTS): leave out the default port, which browsers don't send: " +
          defaultPorts.mkString(", "))
    hosts
  }
}
