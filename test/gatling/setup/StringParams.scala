package gatling.setup

import io.gatling.core.Predef._
import io.gatling.core.session.Expression
import io.gatling.core.session.el.ElCompiler

/** A form parameter's value given as a `String`, Gatling's `#{…}` expressions included, as Gatling converts it itself.
  * Gatling is Scala 2.13 (dependencies practices §1.2c), and its own conversion asks for a proof that the value is no
  * `String`-like type by an ambiguity that Scala 3 finds for every `String`.
  */
trait StringParams {
  implicit def stringParam(value: String): Expression[Any] = ElCompiler.compile[Any](value)

  /** A response header's name, for `header(…)`, which asks for the same proof. */
  def named(header: String): Expression[CharSequence] = ElCompiler.compile[CharSequence](header)
}
