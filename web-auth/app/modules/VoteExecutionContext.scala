package modules

import org.apache.pekko.actor.ActorSystem
import play.api.libs.concurrent.CustomExecutionContext

import javax.inject.{Inject, Singleton}

/** The `vote-dispatcher` thread pool (conf/application.conf) for a juror's vote (the gallery's tile, the large view's
  * vote): since the airtight pause its gate may wait a few seconds for a structural writer of the round
  * ([[db.scalikejdbc.Round.voteGate]]), so the votes have their own threads, off Play's default dispatcher and off the
  * [[BlockingExecutionContext]] every gallery, form save and statistics page needs (db practices §5.6).
  */
@Singleton
class VoteExecutionContext @Inject() (system: ActorSystem)
    extends CustomExecutionContext(system, "vote-dispatcher")
