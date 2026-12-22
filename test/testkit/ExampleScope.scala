package testkit

import db.scalikejdbc.NestedBorrows

/** An example's scope (the test bases' `around`, the apps' calls: `testDbApp`, `OwnDbApp`, `readApp`,
  * `ProductionFilters`' apps): the refusals a test guard records and the example's code may have caught, failed at its
  * end. The live Wikimedia's ([[LiveWikimedia.checked]], testing practices §5.3) and the nesting guard's
  * ([[NestedBorrows.checked]], §2.4a). Each record is kept by scope ([[RefusalRecord]]): the scope sees the
  * refusals on its own thread and those on threads outside any scope, never another example's own.
  */
object ExampleScope {

  def checked[T](body: => T): T = NestedBorrows.checked(LiveWikimedia.checked(body))
}
