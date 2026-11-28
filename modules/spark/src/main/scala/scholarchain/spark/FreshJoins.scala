package scholarchain.spark

import org.apache.spark.sql.{functions => F, Column, DataFrame, Dataset}

/**
 * The one way modules/spark joins two frames (WO-16-S3): both inputs are first re-aliased to
 * themselves, so every column a join input exposes has a fresh attribute ID and no attribute ID can
 * be present in both children of the join.
 *
 * Why: checkpointed frames (LogicalRDD) keep the attribute IDs of the plan they were cut from, so
 * frames derived from one source (for example the `window` column of `Windows.frame`) reach both
 * sides of a join with the same ID. Apache Spark's analyzer repairs that (DeduplicateRelations);
 * Amazon's EMR 3.5.0-amzn-0 runtime failed instead with `[INTERNAL_ERROR] Failure when resolving
 * conflicting references in Join ... Conflicting attributes: "window"` (Experiment A, WO-16-S1 and
 * attempt three). Re-aliasing removes the conflict before the analyzer sees the join.
 *
 * Results and schemas are unchanged: `fresh` keeps every column's name, position, type, nullability
 * and metadata (an Alias of an attribute inherits all of them) and adds only a projection the
 * optimizer collapses. A broadcast hint is applied on top of the re-aliased right frame, directly
 * under the join, as before.
 *
 * Test hook: [[recording]] reports every join made here (call site, both inputs before and after
 * re-aliasing); see PipelineSpec. It costs one volatile read per join when unused.
 */
object FreshJoins {

  /** `df` with every output column re-aliased to itself: same columns, new attribute IDs. */
  def fresh(df: Dataset[_]): DataFrame =
    df.select(df.queryExecution.analyzed.output.map(a => new Column(a).as(a.name)): _*)

  /** One join made through this object, as reported to a [[recording]] observer. */
  final case class JoinRecord(
      site: String,
      joinType: String,
      leftInput: Seq[(String, Long)],
      rightInput: Seq[(String, Long)],
      leftJoined: Seq[(String, Long)],
      rightJoined: Seq[(String, Long)]
  )

  @volatile private var observer: Option[JoinRecord => Unit] = None

  /** Runs `body` with `f` called for every join made here (test hook; not reentrant). */
  private[spark] def recording[A](f: JoinRecord => Unit)(body: => A): A = {
    observer = Some(f)
    try body
    finally observer = None
  }

  private def ids(df: Dataset[_]): Seq[(String, Long)] =
    df.queryExecution.analyzed.output.map(a => (a.name, a.exprId.id))

  private def site(): String =
    Thread
      .currentThread()
      .getStackTrace
      .find(e =>
        !e.getClassName.startsWith("scholarchain.spark.FreshJoins") &&
          e.getClassName.startsWith("scholarchain.")
      )
      .map(e => s"${e.getFileName}:${e.getLineNumber}")
      .getOrElse("unknown")

  /** Re-aliases both inputs, reports them to the observer, and returns the joined pair. */
  private def sides(
      left: Dataset[_],
      right: Dataset[_],
      joinType: String,
      broadcastRight: Boolean
  ): (DataFrame, DataFrame) = {
    val l = fresh(left)
    val r0 = fresh(right)
    val r = if (broadcastRight) F.broadcast(r0) else r0
    observer.foreach(f => f(JoinRecord(site(), joinType, ids(left), ids(right), ids(l), ids(r))))
    (l, r)
  }

  /** Condition join with fresh inputs; `condition` receives the re-aliased right frame. */
  def joinFreshOn(
      left: Dataset[_],
      right: Dataset[_],
      joinType: String,
      broadcastRight: Boolean
  )(condition: DataFrame => Column): DataFrame = {
    val (l, r) = sides(left, right, joinType, broadcastRight)
    l.join(r, condition(r), joinType)
  }

  implicit final class FreshJoinOps[T](private val left: Dataset[T]) extends AnyVal {

    /** `left.join(right, usingColumns, joinType)` with both inputs re-aliased. */
    def joinFresh(
        right: Dataset[_],
        usingColumns: Seq[String],
        joinType: String = "inner"
    ): DataFrame = {
      val (l, r) = sides(left, right, joinType, broadcastRight = false)
      l.join(r, usingColumns, joinType)
    }

    /** As [[joinFresh]], with a broadcast hint on the re-aliased right input. */
    def joinFreshBroadcast(
        right: Dataset[_],
        usingColumns: Seq[String],
        joinType: String = "inner"
    ): DataFrame = {
      val (l, r) = sides(left, right, joinType, broadcastRight = true)
      l.join(r, usingColumns, joinType)
    }

    /** `left.crossJoin(broadcast(right))` with both inputs re-aliased. */
    def crossJoinFreshBroadcast(right: Dataset[_]): DataFrame = {
      val (l, r) = sides(left, right, "cross", broadcastRight = true)
      l.crossJoin(r)
    }
  }
}
