package scholarchain.hadoop.dblp

import java.io.{DataInput, DataOutput, InputStream}

import org.apache.hadoop.fs.{FSDataInputStream, Path}
import org.apache.hadoop.io.{LongWritable, Writable, WritableUtils}
import org.apache.hadoop.io.compress.{CodecPool, CompressionCodecFactory, Decompressor}
import org.apache.hadoop.mapreduce.{InputSplit, JobContext, RecordReader, TaskAttemptContext}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit}
import scholarchain.hadoop.common.HadoopKeys

/** The value of [[DblpXmlInputFormat]]: one top-level record's raw bytes and how it ended. */
final class RawRecordWritable extends Writable {
  var element: String = ""
  var status: RecordStatus = RecordStatus.Complete
  var totalLength: Long = 0L
  var bytes: Array[Byte] = Array.emptyByteArray

  def set(r: ScannedRecord): Unit = {
    element = r.element
    status = r.status
    totalLength = r.totalLength
    bytes = r.bytes
  }

  override def write(out: DataOutput): Unit = {
    WritableUtils.writeString(out, element)
    WritableUtils.writeVInt(out, status.code)
    WritableUtils.writeVLong(out, totalLength)
    WritableUtils.writeVInt(out, bytes.length)
    out.write(bytes)
  }

  override def readFields(in: DataInput): Unit = {
    element = WritableUtils.readString(in)
    status = RecordStatus.fromCode(WritableUtils.readVInt(in))
    totalLength = WritableUtils.readVLong(in)
    val n = WritableUtils.readVInt(in)
    bytes = new Array[Byte](n)
    in.readFully(bytes)
  }
}

/**
 * Input format for dblp.xml: key = absolute byte offset of the record's `<` (LongWritable), value =
 * [[RawRecordWritable]].
 *
 * Uncompressed files are split by Hadoop's usual byte ranges and each split is synchronized on
 * complete records by [[DblpRecordScanner]] (a record belongs to the split holding its opening
 * `<`). Compressed files (for example dblp.xml.gz) are not splittable and are read whole by one
 * mapper. The per-record byte bound is `scholarchain.hadoop.dblp.max-record-bytes`.
 */
final class DblpXmlInputFormat extends FileInputFormat[LongWritable, RawRecordWritable] {

  override protected def isSplitable(context: JobContext, file: Path): Boolean =
    new CompressionCodecFactory(context.getConfiguration).getCodec(file) == null

  override def createRecordReader(
      split: InputSplit,
      context: TaskAttemptContext
  ): RecordReader[LongWritable, RawRecordWritable] = new DblpXmlRecordReader
}

final class DblpXmlRecordReader extends RecordReader[LongWritable, RawRecordWritable] {
  private var fileIn: FSDataInputStream = null
  private var decompressor: Decompressor = null
  private var stream: InputStream = null
  private var scanner: DblpRecordScanner = null
  private val key = new LongWritable()
  private val value = new RawRecordWritable

  override def initialize(genericSplit: InputSplit, context: TaskAttemptContext): Unit = {
    val split = genericSplit.asInstanceOf[FileSplit]
    val conf = context.getConfiguration
    val maxBytes = conf.getInt(HadoopKeys.DblpMaxRecordBytes, -1)
    require(maxBytes >= 1, s"${HadoopKeys.DblpMaxRecordBytes} must be set to an integer >= 1")
    val path = split.getPath
    val fs = path.getFileSystem(conf)
    fileIn = fs.open(path)
    val codec = new CompressionCodecFactory(conf).getCodec(path)
    if (codec == null) {
      val start = split.getStart
      fileIn.seek(start)
      stream = fileIn
      scanner = new DblpRecordScanner(stream, start, start + split.getLength, maxBytes)
    } else {
      decompressor = CodecPool.getDecompressor(codec)
      stream = codec.createInputStream(fileIn, decompressor)
      scanner = new DblpRecordScanner(stream, 0L, Long.MaxValue, maxBytes)
    }
  }

  override def nextKeyValue(): Boolean =
    scanner.next() match {
      case Some(r) =>
        key.set(r.offset)
        value.set(r)
        true
      case None => false
    }

  override def getCurrentKey: LongWritable = key
  override def getCurrentValue: RawRecordWritable = value
  override def getProgress: Float = if (scanner == null) 0.0f else scanner.progress

  override def close(): Unit = {
    try {
      if (stream != null) stream.close()
      else if (fileIn != null) fileIn.close()
    } finally {
      if (decompressor != null) {
        CodecPool.returnDecompressor(decompressor)
        decompressor = null
      }
    }
  }
}
