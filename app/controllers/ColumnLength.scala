package controllers

import play.api.data.validation.{Constraint, Invalid, Valid, ValidationError}

/** A form's text field saved to a VARCHAR column: at most the column's length, its limit read from the one constant
  * the column has (`Round.NameMaxLength`, …), so a value too long is a field error, never the database's "Data too
  * long" (a 500). Counted as MariaDB counts a utf8mb4 column, in characters (code points: an emoji is one), the value
  * as it is saved. Named as Play's maxLength, so the field's input gets that `maxlength` (bs.FieldView) and the error
  * is Play's `error.maxLength`, in the page's language. A browser's `maxlength` counts UTF-16 units (an emoji two), so
  * it stops typing at the limit or before it, never after.
  */
object ColumnLength {

  def apply(max: Int): Constraint[String] = Constraint[String]("constraint.maxLength", max) { s =>
    if (s.codePointCount(0, s.length) <= max) Valid
    else Invalid(ValidationError("error.maxLength", max))
  }
}
