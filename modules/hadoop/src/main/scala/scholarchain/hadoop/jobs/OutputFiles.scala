package scholarchain.hadoop.jobs

import java.io.{BufferedReader, InputStreamReader}
import java.nio.charset.StandardCharsets

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileSystem, Path}
import org.apache.hadoop.io.compress.CompressionCodecFactory

/** Reads the JSON-lines part files a job wrote (compressed or not), for reports and tests. */
object OutputFiles {

  /** The lines of one file, decompressed by the codec its extension names. */
  def readLines(fs: FileSystem, file: Path, conf: Configuration): Vector[String] = {
    val codec = new CompressionCodecFactory(conf).getCodec(file)
    val raw = fs.open(file)
    val in = if (codec == null) raw else codec.createInputStream(raw)
    val reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))
    try Iterator.continually(reader.readLine()).takeWhile(_ != null).toVector
    finally reader.close()
  }

  /**
   * Every line of every visible part file under `dir`, recursing into visible subdirectories (for
   * example `source=openalex/`), files in path order (empty if no dir). Names starting with `_` or
   * `.` are skipped, as Hadoop input listing does.
   */
  def readDir(fs: FileSystem, dir: Path, conf: Configuration): Vector[String] =
    if (!fs.exists(dir)) Vector.empty
    else
      fs.listStatus(dir)
        .toVector
        .filter(s => !s.getPath.getName.startsWith("_") && !s.getPath.getName.startsWith("."))
        .sortBy(_.getPath.getName)
        .flatMap(s =>
          if (s.isDirectory) readDir(fs, s.getPath, conf) else readLines(fs, s.getPath, conf)
        )
}
