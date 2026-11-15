package scholarchain.storage.config

import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}

import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.Try

import com.typesafe.config.{Config, ConfigFactory, ConfigObject, ConfigUtil}
import scholarchain.core.config.VectorIndexNames

/**
 * The keys of `scholarchain.storage-loader` that some storage reader reads, and the refusal of
 * every other key (Phase 13, human decision on finding R-P13-CONF-REFUSE: a misspelt or unknown key
 * refuses the start instead of being silently ignored).
 *
 * The known set is not a hand-maintained list. It is recorded from the readers themselves: every
 * storage reader of the section is run once against an empty configuration seen through a recording
 * proxy, and every leaf path it asks for is a known key. Every reader reads all of its keys
 * unconditionally (it collects every problem instead of stopping at the first), so the recording is
 * complete; a reader that one day reads a key only conditionally would make that key unknown, which
 * the feature tests on the shipped configurations catch (a fail-closed drift, never a silent one).
 *
 * The readers recorded: [[StorageLoaderSettings]], [[EmbeddingQueueSettings]] (embedding-queue,
 * bedrock), [[RowSourceSettings]] (jsonl, item-key-scan), [[ServingSettings]] (serving tables,
 * load, read), [[QueryAuditSettings]], [[ExplorationSettings]] (graph-exploration,
 * evidence-lookup), and [[JobRegistrySettings]].
 *
 * A problem names the key path only (shortened to [[MaxShownPathChars]] characters), never a value.
 */
object StorageLoaderKeys {

  /** The longest key path shown in a problem. */
  val MaxShownPathChars = 200

  /**
   * Accessors that return a whole subtree. A read through one of them is not a leaf read, so it is
   * not recorded (recording it would make every key below it known).
   */
  private val SubtreeAccessors: Set[String] = Set("getValue", "getObject", "getConfig")

  final private class Recorder(delegate: Config) extends InvocationHandler {
    val paths: mutable.LinkedHashSet[String] = mutable.LinkedHashSet.empty
    def invoke(proxy: AnyRef, m: Method, args: Array[AnyRef]): AnyRef = {
      val as = if (args == null) Array.empty[AnyRef] else args
      if (m.getName.startsWith("get") && !SubtreeAccessors.contains(m.getName))
        as.headOption.foreach {
          case p: String => paths += p
          case _         => ()
        }
      try m.invoke(delegate, as: _*)
      catch { case e: InvocationTargetException if e.getCause != null => throw e.getCause }
    }
  }

  private def recordingConfig(): (Config, Recorder) = {
    val recorder = new Recorder(ConfigFactory.empty("storage-loader key discovery"))
    val proxy = Proxy
      .newProxyInstance(classOf[Config].getClassLoader, Array[Class[_]](classOf[Config]), recorder)
      .asInstanceOf[Config]
    (proxy, recorder)
  }

  private def segments(path: String): Vector[String] =
    ConfigUtil.splitPath(path).asScala.toVector

  private val RootSegments: Vector[String] = segments(StorageLoaderSettings.Root)

  /**
   * Every leaf key a storage reader reads, as a full path below `scholarchain.storage-loader` (for
   * example `scholarchain.storage-loader.retry.max-attempts`).
   */
  lazy val known: Set[String] = {
    val (c, recorder) = recordingConfig()
    val noNames = VectorIndexNames("", "", "", "", "")
    // Each reader fails on the empty configuration; only the keys it asked for matter.
    StorageLoaderSettings.parse(c, noNames)
    EmbeddingQueueSettings.parse(c, None)
    RowSourceSettings.jsonLines(c)
    RowSourceSettings.itemKeyScan(c)
    ServingSettings.tables(c)
    ServingSettings.load(c)
    ServingSettings.read(c)
    QueryAuditSettings.fromConfig(c, Vector.empty)
    ExplorationSettings.graph(c)
    ExplorationSettings.evidence(c)
    JobRegistrySettings.fromConfig(c, Vector.empty)
    recorder.paths.toSet.filter { p =>
      Try(segments(p)).toOption.exists(s =>
        s.size > RootSegments.size && s.startsWith(RootSegments)
      )
    }
  }

  private lazy val leaves: Set[Vector[String]] = known.map(p => segments(p).drop(RootSegments.size))
  private lazy val sections: Set[Vector[String]] =
    leaves.flatMap(s => (1 until s.size).map(s.take))

  private def shown(relative: Vector[String]): String =
    ConfigUtil.joinPath((RootSegments ++ relative).asJava).take(MaxShownPathChars)

  /**
   * The problems of the keys of `scholarchain.storage-loader` in `c` that no reader reads, as (key
   * path, message) pairs. A key that is neither a known leaf nor a section holding known leaves is
   * refused, whatever its value: a null value, an empty object, or any scalar or list. A section
   * set to anything but an object (`retry = 5`, `retry = null`) is refused too. Empty when the
   * section is absent (its readers report the missing keys).
   */
  private[config] def unknown(c: Config): Vector[(String, String)] = {
    def walk(o: ConfigObject, at: Vector[String]): Vector[(String, String)] =
      o.keySet.asScala.toVector.sorted.flatMap { k =>
        val path = at :+ k
        if (leaves.contains(path)) Vector.empty
        else if (sections.contains(path))
          o.get(k) match {
            case child: ConfigObject => walk(child, path)
            case _ =>
              val p = shown(path)
              Vector(p -> s"$p: must be a section (an object of settings)")
          }
        else {
          val p = shown(path)
          Vector(p -> s"$p: unknown key (no storage setting reads it; check the spelling)")
        }
      }
    val parent = RootSegments.init.foldLeft(Option(c.root(): ConfigObject)) { (o, k) =>
      o.flatMap(x => Option(x.get(k)).collect { case child: ConfigObject => child })
    }
    parent.flatMap(p => Option(p.get(RootSegments.last))) match {
      case None                  => Vector.empty
      case Some(o: ConfigObject) => walk(o, Vector.empty)
      case Some(_) =>
        val p = shown(Vector.empty)
        Vector(p -> s"$p: must be a section (an object of settings)")
    }
  }

  /** The messages of [[unknown]]: key paths only, never values. */
  def problems(c: Config): Vector[String] = unknown(c).map(_._2)
}
