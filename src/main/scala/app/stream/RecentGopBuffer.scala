package app.stream

import java.util.concurrent.atomic.AtomicReference
import org.apache.pekko.util.ByteString
import MpegTsTypes.OptPts

object RecentGopBuffer {
  final case class ReplaySlice(
    bytes: ByteString
  , gopCount: Int
  )

  private final case class ChunkEntry(
    rawChunk: ByteString
  , startOff: Int
  , endOff: Int
  ) {
    def length: Int = math.max(0, endOff - startOff)

    def slice: ByteString =
      if (startOff == 0 && endOff == rawChunk.length) rawChunk
      else rawChunk.slice(startOff, endOff)
  }

  private final case class GopEntry(
    startPts: OptPts
  , endPts: OptPts
  , totalBytes: Int
  , chunks: Vector[ChunkEntry]
  )

  private final case class Snapshot(
    gops: Vector[GopEntry]
  , totalBytes: Int
  )

  private object Snapshot {
    val Empty: Snapshot = Snapshot(Vector.empty, 0)
  }
}

final class RecentGopBuffer(
  val maxGops: Int = 2
, val maxBytes: Int = 8 * 1024 * 1024
, val maxDurationTicks: Long = 405000L // 4.5s @ 90kHz
) {
  import RecentGopBuffer.{ChunkEntry, GopEntry, ReplaySlice, Snapshot}

  private val effectiveMaxGops: Int = math.max(0, math.min(64, maxGops))
  private val effectiveMaxBytes: Int = math.max(0, math.min(64 * 1024 * 1024, maxBytes))
  private val effectiveMaxDurationTicks: Long = math.max(0L, math.min(5400000L, maxDurationTicks))
  private val state = new AtomicReference[Snapshot](Snapshot.Empty)

  def isEnabled: Boolean =
    effectiveMaxGops > 0 && effectiveMaxBytes > 0 && effectiveMaxDurationTicks > 0L

  def recordChunk(
    chunk: ByteString
  , firstKeyframePacketByteOffset: Int
  , latestVideoPts: OptPts
  ): Unit =
    if (isEnabled && chunk.nonEmpty) {
      val kOff =
        if (firstKeyframePacketByteOffset >= 0 && firstKeyframePacketByteOffset < chunk.length) {
          firstKeyframePacketByteOffset
        } else {
          -1
        }
      var updated = false
      while (!updated) {
        val cur = state.get()
        val next = computeNextSnapshot(cur, chunk, kOff, latestVideoPts)
        if (next eq cur) {
          updated = true
        } else {
          updated = state.compareAndSet(cur, next)
        }
      }
    }

  def clear(): Unit =
    state.set(Snapshot.Empty)

  def currentBytes: Int =
    state.get().totalBytes

  def replayPrefixBefore(firstLiveChunk: ByteString): Option[ReplaySlice] = {
    val snap = state.get()
    if (snap.gops.isEmpty || firstLiveChunk.isEmpty) {
      None
    } else {
      val b = ByteString.newBuilder
      var foundLive = false
      var gopsIncluded = 0
      var gIdx = 0
      while (gIdx < snap.gops.length && !foundLive) {
        val gop = snap.gops(gIdx)
        var cIdx = 0
        var gopContributed = false
        while (cIdx < gop.chunks.length && !foundLive) {
          val entry = gop.chunks(cIdx)
          if (entry.rawChunk eq firstLiveChunk) {
            foundLive = true
          } else if (entry.length > 0) {
            val _ = b ++= entry.slice
            gopContributed = true
          }
          cIdx += 1
        }
        if (gopContributed) {
          gopsIncluded += 1
        }
        gIdx += 1
      }
      if (!foundLive) {
        None
      } else {
        val bytes = b.result()
        if (bytes.isEmpty) None
        else Some(ReplaySlice(bytes, gopsIncluded))
      }
    }
  }

  private def computeNextSnapshot(
    cur: Snapshot
  , chunk: ByteString
  , kOff: Int
  , latestVideoPts: OptPts
  ): Snapshot =
    if (cur.gops.isEmpty) {
      if (kOff < 0) {
        cur
      } else {
        val entry = ChunkEntry(chunk, kOff, chunk.length)
        val gop = GopEntry(
          startPts = latestVideoPts
        , endPts = latestVideoPts
        , totalBytes = entry.length
        , chunks = Vector(entry)
        )
        evict(Vector(gop), entry.length, latestVideoPts)
      }
    } else if (kOff < 0) {
      val last = cur.gops.last
      val entry = ChunkEntry(chunk, 0, chunk.length)
      val nextStartPts = if (last.startPts.isDefined) last.startPts else latestVideoPts
      val nextEndPts = if (latestVideoPts.isDefined) latestVideoPts else last.endPts
      val updatedLast = last.copy(
        startPts = nextStartPts
      , endPts = nextEndPts
      , totalBytes = last.totalBytes + entry.length
      , chunks = last.chunks :+ entry
      )
      val nextGops = cur.gops.updated(cur.gops.length - 1, updatedLast)
      evict(nextGops, cur.totalBytes + entry.length, latestVideoPts)
    } else if (kOff == 0) {
      val entry = ChunkEntry(chunk, 0, chunk.length)
      val newGop = GopEntry(
        startPts = latestVideoPts
      , endPts = latestVideoPts
      , totalBytes = entry.length
      , chunks = Vector(entry)
      )
      evict(cur.gops :+ newGop, cur.totalBytes + entry.length, latestVideoPts)
    } else {
      val tailEntry = ChunkEntry(chunk, 0, kOff)
      val last = cur.gops.last
      val nextLastStartPts = if (last.startPts.isDefined) last.startPts else latestVideoPts
      val updatedLast = last.copy(
        startPts = nextLastStartPts
      , totalBytes = last.totalBytes + tailEntry.length
      , chunks = last.chunks :+ tailEntry
      )
      val headEntry = ChunkEntry(chunk, kOff, chunk.length)
      val newGop = GopEntry(
        startPts = latestVideoPts
      , endPts = latestVideoPts
      , totalBytes = headEntry.length
      , chunks = Vector(headEntry)
      )
      val nextGops = cur.gops.updated(cur.gops.length - 1, updatedLast) :+ newGop
      evict(nextGops, cur.totalBytes + chunk.length, latestVideoPts)
    }

  private def evict(
    initialGops: Vector[GopEntry]
  , initialBytes: Int
  , latestVideoPts: OptPts
  ): Snapshot = {
    var gops = initialGops
    var total = initialBytes

    while (gops.size > effectiveMaxGops) {
      total -= gops.head.totalBytes
      gops = gops.tail
    }

    while (gops.size > 1 && total > effectiveMaxBytes) {
      total -= gops.head.totalBytes
      gops = gops.tail
    }

    if (latestVideoPts.isDefined) {
      val latestPts = latestVideoPts.get
      while (
        gops.size > 1 &&
        gops.head.startPts.isDefined &&
        latestPts.signedDiff(gops.head.startPts.rawValue) > effectiveMaxDurationTicks
      ) {
        total -= gops.head.totalBytes
        gops = gops.tail
      }
    }

    if (gops.size == 1 && total > effectiveMaxBytes) {
      Snapshot.Empty
    } else {
      Snapshot(gops, total)
    }
  }
}
