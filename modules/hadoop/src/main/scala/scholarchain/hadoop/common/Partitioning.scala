package scholarchain.hadoop.common

import org.apache.hadoop.io.Text
import org.apache.hadoop.mapreduce.Partitioner

/**
 * Explicit partitioner for tagged Text keys (`<tag>|<id>`): partition = (h & Int.MaxValue) mod R,
 * where h is the 31-polynomial over the key's UTF-8 bytes (`h = 31 * h + byte`, bytes signed,
 * starting at 1; the same function as Hadoop's `WritableComparator.hashBytes`). It depends only on
 * the key bytes and R, never on the JVM, the value, or the input order, so the same key always
 * lands in the same reducer for a given reducer count. The whole key (tag included) is hashed, so
 * works, venues, and rejects spread over every reducer.
 */
final class TaggedKeyPartitioner extends Partitioner[Text, Text] {
  override def getPartition(key: Text, value: Text, numPartitions: Int): Int =
    TaggedKeyPartitioner.partitionOf(key.getBytes, key.getLength, numPartitions)
}

object TaggedKeyPartitioner {
  def hash(bytes: Array[Byte], length: Int): Int = {
    var h = 1
    var i = 0
    while (i < length) { h = 31 * h + bytes(i); i += 1 }
    h
  }

  def partitionOf(bytes: Array[Byte], length: Int, numPartitions: Int): Int =
    (hash(bytes, length) & Int.MaxValue) % numPartitions
}
