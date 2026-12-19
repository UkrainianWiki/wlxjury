// The positive control of scripts/varargs-widening.py (dependencies practices §1.2b): compiled only
// into the scan's run, never run. An Int literal into Long* with a later list's default used is the
// shape Scala 2.13.18 miscompiles; the scan must report it here, or it would be blind elsewhere.
package varargscontrol

object VarargsWideningControl {
  trait S
  object AutoS extends S
  def create(ids: Long*)(implicit s: S = AutoS): Seq[Long] = ids
  def lifted: Seq[Long] = create(10)
}
