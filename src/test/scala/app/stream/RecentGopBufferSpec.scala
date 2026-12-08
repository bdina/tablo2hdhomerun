package app.stream

import org.apache.pekko.util.ByteString
import org.junit.runner.RunWith
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike
import org.scalatestplus.junit.JUnitRunner
import MpegTsTypes.OptPts

@RunWith(classOf[JUnitRunner])
class RecentGopBufferSpec extends AnyWordSpecLike with Matchers {

  private def makePacket(pid: Int, tag: Byte): ByteString = {
    val arr = Array.fill[Byte](188)(tag)
    arr(0) = 0x47.toByte
    arr(1) = ((pid >> 8) & 0x1F).toByte
    arr(2) = (pid & 0xFF).toByte
    arr(3) = 0x10.toByte
    ByteString(arr)
  }

  "RecentGopBuffer" should {

    "extract contiguous eq replay slices across multi-chunk GOPs and split-chunk keyframe boundaries" in {
      val buf = new RecentGopBuffer(maxGops = 2, maxBytes = 1024 * 1024, maxDurationTicks = 405000L)

      val lead0 = makePacket(0x101, 0x01)
      val lead1 = makePacket(0x101, 0x02)
      val kf1 = makePacket(0x101, 0x10)
      val gop1Pkt1 = makePacket(0x101, 0x11)
      val c1 = lead0 ++ lead1 ++ kf1 ++ gop1Pkt1 // keyframe #1 at offset 376

      val gop1Pkt2 = makePacket(0x101, 0x12)
      val gop1Pkt3 = makePacket(0x101, 0x13)
      val c2 = gop1Pkt2 ++ gop1Pkt3

      val gop1Tail = makePacket(0x101, 0x14)
      val kf2 = makePacket(0x101, 0x20)
      val gop2Pkt1 = makePacket(0x101, 0x21)
      val c3 = gop1Tail ++ kf2 ++ gop2Pkt1 // keyframe #2 at offset 188

      val gop2Pkt2 = makePacket(0x101, 0x22)
      val c4 = gop2Pkt2

      buf.recordChunk(c1, firstKeyframePacketByteOffset = 376, latestVideoPts = OptPts(90000L))
      buf.recordChunk(c2, firstKeyframePacketByteOffset = -1, latestVideoPts = OptPts(93003L))
      buf.recordChunk(c3, firstKeyframePacketByteOffset = 188, latestVideoPts = OptPts(120000L))
      buf.recordChunk(c4, firstKeyframePacketByteOffset = -1, latestVideoPts = OptPts(123003L))

      // Live attach on c4 -> replay starts at kf1 (c1[376..end]) through end of c3, zero duplicates/gaps
      val sliceBeforeC4 = buf.replayPrefixBefore(c4)
      val _ = sliceBeforeC4 shouldBe defined
      val _ = sliceBeforeC4.get.gopCount shouldBe 2
      val _ = sliceBeforeC4.get.bytes shouldBe (kf1 ++ gop1Pkt1 ++ c2 ++ c3)

      // Live attach on c3 -> replay starts at kf1 through end of c2 (stops strictly before c3[0..])
      val sliceBeforeC3 = buf.replayPrefixBefore(c3)
      val _ = sliceBeforeC3 shouldBe defined
      val _ = sliceBeforeC3.get.gopCount shouldBe 1
      val _ = sliceBeforeC3.get.bytes shouldBe (kf1 ++ gop1Pkt1 ++ c2)

      // Live attach on c1 -> nothing precedes byte 0 of c1, so returns None
      buf.replayPrefixBefore(c1) shouldBe None
    }

    "evict oldest GOPs beyond maxGops = 2" in {
      val buf = new RecentGopBuffer(maxGops = 2, maxBytes = 1024 * 1024, maxDurationTicks = 405000L)

      val c1 = makePacket(0x101, 0x10)
      val c2 = makePacket(0x101, 0x20)
      val c3 = makePacket(0x101, 0x30)
      val c4 = makePacket(0x101, 0x31)

      buf.recordChunk(c1, firstKeyframePacketByteOffset = 0, latestVideoPts = OptPts(90000L))
      buf.recordChunk(c2, firstKeyframePacketByteOffset = 0, latestVideoPts = OptPts(120000L))
      buf.recordChunk(c3, firstKeyframePacketByteOffset = 0, latestVideoPts = OptPts(150000L))
      buf.recordChunk(c4, firstKeyframePacketByteOffset = -1, latestVideoPts = OptPts(153003L))

      // c1 should have been evicted; c2 and c3 remain
      val _ = buf.currentBytes shouldBe (c2.length + c3.length + c4.length)
      val slice = buf.replayPrefixBefore(c4)
      val _ = slice shouldBe defined
      val _ = slice.get.gopCount shouldBe 2
      slice.get.bytes shouldBe (c2 ++ c3)
    }

    "enforce maxBytes eviction across GOPs and reset single oversized active GOP" in {
      val pkt = makePacket(0x101, 0x11)
      val gop1 = pkt ++ pkt // 376 bytes
      val gop2 = pkt ++ pkt // 376 bytes
      val gop3 = pkt ++ pkt // 376 bytes
      val buf = new RecentGopBuffer(maxGops = 4, maxBytes = 752, maxDurationTicks = 405000L)

      buf.recordChunk(gop1, firstKeyframePacketByteOffset = 0, latestVideoPts = OptPts(90000L))
      buf.recordChunk(gop2, firstKeyframePacketByteOffset = 0, latestVideoPts = OptPts(120000L))
      val _ = buf.currentBytes shouldBe 752

      // Adding gop3 brings total to 1128 > 752 -> evicts gop1, keeping gop2 + gop3 (752 bytes)
      buf.recordChunk(gop3, firstKeyframePacketByteOffset = 0, latestVideoPts = OptPts(150000L))
      val _ = buf.currentBytes shouldBe 752
      val slice = buf.replayPrefixBefore(gop3)
      val _ = slice shouldBe defined
      val _ = slice.get.bytes shouldBe gop2

      // Extending the single active GOP past maxBytes drops/resets until the next keyframe
      val smallBuf = new RecentGopBuffer(maxGops = 2, maxBytes = 400, maxDurationTicks = 405000L)
      val c1 = pkt ++ pkt // 376 bytes <= 400
      val c2 = pkt        // +188 = 564 > 400 with only 1 GOP
      smallBuf.recordChunk(c1, firstKeyframePacketByteOffset = 0, latestVideoPts = OptPts(90000L))
      val _ = smallBuf.currentBytes shouldBe 376
      smallBuf.recordChunk(c2, firstKeyframePacketByteOffset = -1, latestVideoPts = OptPts(93003L))
      smallBuf.currentBytes shouldBe 0
    }

    "evict oldest GOP when duration exceeds maxDurationTicks (4.5s) for low-bitrate SD" in {
      val buf = new RecentGopBuffer(maxGops = 4, maxBytes = 8 * 1024 * 1024, maxDurationTicks = 405000L)

      val gop1 = makePacket(0x101, 0x10)
      val gop2 = makePacket(0x101, 0x20)
      val tail2 = makePacket(0x101, 0x21)

      buf.recordChunk(gop1, firstKeyframePacketByteOffset = 0, latestVideoPts = OptPts(90000L))
      buf.recordChunk(gop2, firstKeyframePacketByteOffset = 0, latestVideoPts = OptPts(300000L))
      // 300000 - 90000 = 210000 <= 405000 -> both kept
      val _ = buf.currentBytes shouldBe (gop1.length + gop2.length)

      // Latest PTS advances to 500000 -> 500000 - 90000 = 410000 > 405000 -> gop1 evicted
      buf.recordChunk(tail2, firstKeyframePacketByteOffset = -1, latestVideoPts = OptPts(500000L))
      val _ = buf.currentBytes shouldBe (gop2.length + tail2.length)
      val slice = buf.replayPrefixBefore(tail2)
      val _ = slice shouldBe defined
      val _ = slice.get.gopCount shouldBe 1
      slice.get.bytes shouldBe gop2
    }

    "clear retained GOPs on freeze or discontinuity and ignore chunks before first keyframe" in {
      val buf = new RecentGopBuffer()
      val nonKey = makePacket(0x101, 0x05)
      val key = makePacket(0x101, 0x10)
      val follow = makePacket(0x101, 0x11)

      buf.recordChunk(nonKey, firstKeyframePacketByteOffset = -1, latestVideoPts = OptPts(90000L))
      val _ = buf.currentBytes shouldBe 0

      buf.recordChunk(key, firstKeyframePacketByteOffset = 0, latestVideoPts = OptPts(93003L))
      buf.recordChunk(follow, firstKeyframePacketByteOffset = -1, latestVideoPts = OptPts(96006L))
      val _ = buf.currentBytes shouldBe (key.length + follow.length)

      buf.clear()
      val _ = buf.currentBytes shouldBe 0
      buf.replayPrefixBefore(follow) shouldBe None
    }

    "return None on replayPrefixBefore miss or when buffer is disabled" in {
      val buf = new RecentGopBuffer()
      val key = makePacket(0x101, 0x10)
      val follow = makePacket(0x101, 0x11)
      val unseen = makePacket(0x101, 0x12)

      buf.recordChunk(key, firstKeyframePacketByteOffset = 0, latestVideoPts = OptPts(90000L))
      buf.recordChunk(follow, firstKeyframePacketByteOffset = -1, latestVideoPts = OptPts(93003L))

      // Exact reference check: structurally identical unseen ByteString must not match eq
      val _ = buf.replayPrefixBefore(unseen) shouldBe None
      val _ = buf.replayPrefixBefore(ByteString.fromArray(follow.toArray)) shouldBe None

      val disabled = new RecentGopBuffer(maxGops = 0)
      val _ = disabled.isEnabled shouldBe false
      disabled.recordChunk(key, firstKeyframePacketByteOffset = 0, latestVideoPts = OptPts(90000L))
      disabled.replayPrefixBefore(key) shouldBe None
    }
  }
}
