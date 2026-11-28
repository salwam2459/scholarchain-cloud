package org.apache.spark

/**
 * Test-only access to SparkContext's private listener bus, so a spec can wait until every queued
 * QueryExecutionListener event has been delivered before it asserts on them (WO-16-S3).
 */
object ListenerBusDrain {
  def drain(sc: SparkContext, timeoutMillis: Long): Unit =
    sc.listenerBus.waitUntilEmpty(timeoutMillis)
}
