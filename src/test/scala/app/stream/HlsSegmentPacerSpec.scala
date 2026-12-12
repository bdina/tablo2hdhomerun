package app.stream

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.util.ByteString
import org.junit.runner.RunWith
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike
import org.scalatestplus.junit.JUnitRunner

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

@RunWith(classOf[JUnitRunner])
class HlsSegmentPacerSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers {

  private def makePackets(count: Int): ByteString = {
    val builder = ByteString.newBuilder
    var i = 0
    while (i < count) {
      val arr = Array.fill[Byte](HlsSegmentPacer.PacketSize)((i & 0xFF).toByte)
      arr(0) = 0x47.toByte
      arr(1) = 0x01.toByte
      arr(2) = 0x00.toByte
      arr(3) = (0x10 | (i & 0x0F)).toByte
      val _ = builder.putBytes(arr)
      i += 1
    }
    builder.result()
  }

  private def splitChunks(data: ByteString, chunkSize: Int): Vector[ByteString] =
    data.grouped(chunkSize).toVector

  "HlsSegmentPacer" should {
    "emit 188-byte aligned chunks even from unaligned input chunks" in {
      val input = makePackets(60)
      val chunks = splitChunks(input, 100)
      val pacedCount = new AtomicInteger(0)
      val flow = HlsSegmentPacer.paceSegment(
        segmentDurationSec = 0.35
      , segmentOrdinal = 3L
      , hasQueuedSegments = () => false
      , config = HlsSegmentPacer.Config(enabled = true, paceRatio = 0.85, tickMs = 25, initialBurstSegments = 2)
      , onSegmentPaced = () => {
          val _ = pacedCount.incrementAndGet()
        }
      )

      val emitted = Source(chunks).via(flow).runWith(Sink.seq).futureValue
      val _ = emitted.nonEmpty shouldBe true
      val _ = emitted.foreach(chunk => (chunk.length % HlsSegmentPacer.PacketSize) shouldBe 0)
      val _ = emitted.foldLeft(ByteString.empty)(_ ++ _) shouldBe input
      pacedCount.get() shouldBe 1
    }

    "bypass pacing during initial burst segments" in {
      val input = makePackets(40)
      val pacedCount = new AtomicInteger(0)
      val flow = HlsSegmentPacer.paceSegment(
        segmentDurationSec = 2.0
      , segmentOrdinal = 2L
      , hasQueuedSegments = () => false
      , config = HlsSegmentPacer.Config(enabled = true, paceRatio = 0.88, tickMs = 25, initialBurstSegments = 2)
      , onSegmentPaced = () => {
          val _ = pacedCount.incrementAndGet()
        }
      )

      val startNs = System.nanoTime()
      val out = Source.single(input).via(flow).runWith(Sink.fold(ByteString.empty)(_ ++ _)).futureValue
      val elapsedMs = (System.nanoTime() - startNs) / 1000000L

      val _ = out shouldBe input
      val _ = elapsedMs should be < 400L
      pacedCount.get() shouldBe 0
    }

    "bypass pacing when disabled or given non-positive or non-finite inputs" in {
      val input = makePackets(40)
      val cases = Seq(
        (2.0, HlsSegmentPacer.Config(enabled = false, paceRatio = 0.88, tickMs = 25, initialBurstSegments = 2))
      , (2.0, HlsSegmentPacer.Config(enabled = true, paceRatio = 0.0, tickMs = 25, initialBurstSegments = 2))
      , (2.0, HlsSegmentPacer.Config(enabled = true, paceRatio = Double.NaN, tickMs = 25, initialBurstSegments = 2))
      , (0.2, HlsSegmentPacer.Config(enabled = true, paceRatio = 0.88, tickMs = 25, initialBurstSegments = 2))
      , (Double.PositiveInfinity, HlsSegmentPacer.Config(enabled = true, paceRatio = 0.88, tickMs = 25, initialBurstSegments = 2))
      )

      cases.foreach { case (dur, cfg) =>
        val pacedCount = new AtomicInteger(0)
        val flow = HlsSegmentPacer.paceSegment(
          segmentDurationSec = dur
        , segmentOrdinal = 3L
        , hasQueuedSegments = () => false
        , config = cfg
        , onSegmentPaced = () => {
            val _ = pacedCount.incrementAndGet()
          }
        )
        val startNs = System.nanoTime()
        val out = Source.single(input).via(flow).runWith(Sink.fold(ByteString.empty)(_ ++ _)).futureValue
        val elapsedMs = (System.nanoTime() - startNs) / 1000000L
        val _ = out shouldBe input
        val _ = elapsedMs should be < 400L
        val _ = pacedCount.get() shouldBe 0
      }
      succeed
    }

    "pace live-edge segment across roughly duration * paceRatio" in {
      val input = makePackets(80)
      val pacedCount = new AtomicInteger(0)
      val flow = HlsSegmentPacer.paceSegment(
        segmentDurationSec = 0.35
      , segmentOrdinal = 3L
      , hasQueuedSegments = () => false
      , config = HlsSegmentPacer.Config(enabled = true, paceRatio = 0.85, tickMs = 25, initialBurstSegments = 2)
      , onSegmentPaced = () => {
          val _ = pacedCount.incrementAndGet()
        }
      )

      val startNs = System.nanoTime()
      val emitted = Source(splitChunks(input, 376)).via(flow).runWith(Sink.seq).futureValue
      val elapsedMs = (System.nanoTime() - startNs) / 1000000L

      val _ = emitted.size should be > 1
      val _ = emitted.foreach(chunk => (chunk.length % HlsSegmentPacer.PacketSize) shouldBe 0)
      val _ = emitted.foldLeft(ByteString.empty)(_ ++ _) shouldBe input
      val _ = elapsedMs should be >= 220L
      val _ = elapsedMs should be < 600L
      pacedCount.get() shouldBe 1
    }

    "flush remaining buffer immediately when queued segments arrive mid-segment" in {
      val input = makePackets(80)
      val hasQueued = new AtomicBoolean(false)
      val firstChunkSeen = new AtomicBoolean(false)
      val flow = HlsSegmentPacer.paceSegment(
        segmentDurationSec = 1.5
      , segmentOrdinal = 3L
      , hasQueuedSegments = () => hasQueued.get()
      , config = HlsSegmentPacer.Config(enabled = true, paceRatio = 0.88, tickMs = 25, initialBurstSegments = 2)
      )

      val startNs = System.nanoTime()
      val emitted = Source
        .single(input)
        .via(flow)
        .map { chunk =>
          if (firstChunkSeen.compareAndSet(false, true)) {
            hasQueued.set(true)
          }
          chunk
        }
        .runWith(Sink.seq)
        .futureValue
      val elapsedMs = (System.nanoTime() - startNs) / 1000000L

      val _ = emitted.foreach(chunk => (chunk.length % HlsSegmentPacer.PacketSize) shouldBe 0)
      val _ = emitted.foldLeft(ByteString.empty)(_ ++ _) shouldBe input
      elapsedMs should be < 500L
    }

    "fast-drain immediately if queued segments already exist at start" in {
      val input = makePackets(40)
      val pacedCount = new AtomicInteger(0)
      val flow = HlsSegmentPacer.paceSegment(
        segmentDurationSec = 1.5
      , segmentOrdinal = 3L
      , hasQueuedSegments = () => true
      , config = HlsSegmentPacer.Config(enabled = true, paceRatio = 0.88, tickMs = 25, initialBurstSegments = 2)
      , onSegmentPaced = () => {
          val _ = pacedCount.incrementAndGet()
        }
      )

      val startNs = System.nanoTime()
      val out = Source.single(input).via(flow).runWith(Sink.fold(ByteString.empty)(_ ++ _)).futureValue
      val elapsedMs = (System.nanoTime() - startNs) / 1000000L

      val _ = out shouldBe input
      val _ = elapsedMs should be < 400L
      pacedCount.get() shouldBe 0
    }

    "pace a multi-chunk ~1.5 MB segment pushed as 10 chunks across 25 ms ticks without corruption" in {
      val packetCount = 8000
      val input = makePackets(packetCount)
      val chunks = splitChunks(input, input.length / 10)
      val _ = chunks.size shouldBe 10
      val pacedCount = new AtomicInteger(0)
      val flow = HlsSegmentPacer.paceSegment(
        segmentDurationSec = 0.35
      , segmentOrdinal = 3L
      , hasQueuedSegments = () => false
      , config = HlsSegmentPacer.Config(enabled = true, paceRatio = 0.85, tickMs = 25, initialBurstSegments = 2)
      , onSegmentPaced = () => {
          val _ = pacedCount.incrementAndGet()
        }
      )

      val emitted = Source(chunks).via(flow).runWith(Sink.seq).futureValue
      val _ = emitted.size should be > 1
      val _ = emitted.foreach(chunk => (chunk.length % HlsSegmentPacer.PacketSize) shouldBe 0)
      val _ = emitted.foldLeft(ByteString.empty)(_ ++ _) shouldBe input
      pacedCount.get() shouldBe 1
    }
  }
}
