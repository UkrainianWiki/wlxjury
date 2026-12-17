package services

import play.api.Configuration

import javax.inject.{Inject, Singleton}

/** Whether new rounds may choose criteria (`rounds.criteria.enabled`, off by default: the maintainer's decision of
  * 2026-12-01, "Hide for new setups"). Off: the round form and the jurors form have no criteria selects and no link
  * to the catalogue, a save ignores posted criteria, and the catalogue's pages answer 404
  * ([[controllers.CriteriaController]]). A round that has criteria keeps them: its forms list them read only, and its
  * votes, results and history work as before. On: everything as before the switch.
  *
  * Read once at start (bound eagerly in [[modules.AppModule]]): a key of `rounds.criteria` other than `enabled` (a
  * misspelling that would silently leave criteria off) or a value HOCON does not read as true or false (it reads
  * yes/no and on/off as true/false) fails the start.
  */
@Singleton
class CriteriaSwitch @Inject() (config: Configuration) {
  val enabled: Boolean = CriteriaSwitch.read(config)
}

object CriteriaSwitch {

  val Key = "rounds.criteria.enabled"

  /** The switch for a spec or a controller built by hand. */
  def of(enabled: Boolean): CriteriaSwitch = new CriteriaSwitch(Configuration(Key -> enabled))

  /** `rounds.criteria.enabled`, false when absent; any other key under `rounds.criteria` refused: its immediate keys
    * (`subKeys`), so a key set to null or to an object counts too (`keys` reads only the leaf values that aren't null).
    */
  def read(config: Configuration): Boolean = {
    val unknown = config.getOptional[Configuration]("rounds.criteria").fold(Set.empty[String])(_.subKeys) - "enabled"
    require(unknown.isEmpty,
      s"Unknown setting under rounds.criteria: ${unknown.toSeq.sorted.mkString(", ")} " +
        s"(the only one is $Key)")
    config.getOptional[Boolean](Key).getOrElse(false)
  }
}
