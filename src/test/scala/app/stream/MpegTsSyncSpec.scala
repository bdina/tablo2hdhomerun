package app.stream

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.stream.scaladsl.{Flow, Sink, Source}
import org.apache.pekko.util.ByteString
import org.junit.runner.RunWith
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike
import org.scalatestplus.junit.JUnitRunner

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{Future, Promise}
import scala.concurrent.duration._

object MpegTsSyncSpec {
  def buildPatPacket(pmtPid: Int): ByteString = {
    val arr = Array.fill[Byte](188)(0xFF.toByte)
    arr(0) = 0x47.toByte
    arr(1) = 0x40.toByte // PUSI = 1, PID = 0
    arr(2) = 0x00.toByte
    arr(3) = 0x10.toByte // payload only, CC = 0
    arr(4) = 0x00.toByte // pointer field = 0
    // Table section starts at offset 5
    arr(5) = 0x00.toByte // table_id = 0x00 (PAT)
    arr(6) = 0xB0.toByte // section syntax indicator
    arr(7) = 0x0D.toByte // section_length = 13 (5 bytes header + 4 bytes entry + 4 bytes CRC)
    arr(8) = 0x00.toByte // transport_stream_id
    arr(9) = 0x01.toByte
    arr(10) = 0xC1.toByte // version / current_next
    arr(11) = 0x00.toByte // section_number
    arr(12) = 0x00.toByte // last_section_number
    // Program entry (4 bytes)
    arr(13) = 0x00.toByte // program_number = 1
    arr(14) = 0x01.toByte
    arr(15) = (0xE0 | ((pmtPid >> 8) & 0x1F)).toByte
    arr(16) = (pmtPid & 0xFF).toByte
    // CRC (4 bytes)
    arr(17) = 0x00.toByte
    arr(18) = 0x00.toByte
    arr(19) = 0x00.toByte
    arr(20) = 0x00.toByte
    ByteString(arr)
  }

  def buildPmtPacket(pmtPid: Int): ByteString = {
    val arr = Array.fill[Byte](188)(0xFF.toByte)
    arr(0) = 0x47.toByte
    arr(1) = (0x40 | ((pmtPid >> 8) & 0x1F)).toByte // PUSI = 1
    arr(2) = (pmtPid & 0xFF).toByte
    arr(3) = 0x10.toByte // payload only, CC = 0
    arr(4) = 0x00.toByte // pointer field
    arr(5) = 0x02.toByte // table_id = 0x02 (PMT)
    ByteString(arr)
  }

  def buildFullPmtPacket(pmtPid: Int, pcrPid: Int, videoPid: Int): ByteString = {
    val arr = Array.fill[Byte](188)(0xFF.toByte)
    arr(0) = 0x47.toByte
    arr(1) = (0x40 | ((pmtPid >> 8) & 0x1F)).toByte // PUSI = 1
    arr(2) = (pmtPid & 0xFF).toByte
    arr(3) = 0x10.toByte // payload only, CC = 0
    arr(4) = 0x00.toByte // pointer field = 0
    // Table section starts at offset 5
    arr(5) = 0x02.toByte // table_id = 0x02 (PMT)
    // section_length = 9 (header) + 5 (video stream entry) + 4 (CRC) = 18 = 0x0012
    arr(6) = 0xB0.toByte
    arr(7) = 0x12.toByte
    arr(8) = 0x00.toByte // program number
    arr(9) = 0x01.toByte
    arr(10) = 0xC1.toByte // version / current_next
    arr(11) = 0x00.toByte // section_number
    arr(12) = 0x00.toByte // last_section_number
    // PCR PID at offset 5 + 8 = 13, 14
    arr(13) = (0xE0 | ((pcrPid >> 8) & 0x1F)).toByte
    arr(14) = (pcrPid & 0xFF).toByte
    // Program info length at offset 5 + 10 = 15, 16 -> 0
    arr(15) = 0xF0.toByte
    arr(16) = 0x00.toByte
    // Stream entry starts at offset 5 + 12 = 17
    arr(17) = 0x02.toByte // stream_type = 0x02 (MPEG-2 Video)
    arr(18) = (0xE0 | ((videoPid >> 8) & 0x1F)).toByte
    arr(19) = (videoPid & 0xFF).toByte
    arr(20) = 0xF0.toByte // ES info length = 0
    arr(21) = 0x00.toByte
    // CRC (4 bytes at 22, 23, 24, 25)
    arr(22) = 0x00.toByte
    arr(23) = 0x00.toByte
    arr(24) = 0x00.toByte
    arr(25) = 0x00.toByte
    ByteString(arr)
  }

  def buildFullPmtPacketWithAudio(
    pmtPid: Int
  , pcrPid: Int
  , videoPid: Int
  , videoStreamType: Int = 0x02
  , audioPid: Int = 0x0102
  , audioStreamType: Int = 0x81
  ): ByteString = {
    val arr = Array.fill[Byte](188)(0xFF.toByte)
    arr(0) = 0x47.toByte
    arr(1) = (0x40 | ((pmtPid >> 8) & 0x1F)).toByte // PUSI = 1
    arr(2) = (pmtPid & 0xFF).toByte
    arr(3) = 0x10.toByte // payload only, CC = 0
    arr(4) = 0x00.toByte // pointer field = 0
    // Table section starts at offset 5
    arr(5) = 0x02.toByte // table_id = 0x02 (PMT)
    // section_length = 9 (header) + 5 (video entry) + 5 (audio entry) + 4 (CRC) = 23 = 0x0017
    arr(6) = 0xB0.toByte
    arr(7) = 0x17.toByte
    arr(8) = 0x00.toByte // program number
    arr(9) = 0x01.toByte
    arr(10) = 0xC1.toByte // version / current_next
    arr(11) = 0x00.toByte // section_number
    arr(12) = 0x00.toByte // last_section_number
    // PCR PID at offset 13, 14
    arr(13) = (0xE0 | ((pcrPid >> 8) & 0x1F)).toByte
    arr(14) = (pcrPid & 0xFF).toByte
    // Program info length -> 0
    arr(15) = 0xF0.toByte
    arr(16) = 0x00.toByte
    // Video stream entry at offset 17
    arr(17) = (videoStreamType & 0xFF).toByte
    arr(18) = (0xE0 | ((videoPid >> 8) & 0x1F)).toByte
    arr(19) = (videoPid & 0xFF).toByte
    arr(20) = 0xF0.toByte // ES info length = 0
    arr(21) = 0x00.toByte
    // Audio stream entry at offset 22
    arr(22) = (audioStreamType & 0xFF).toByte
    arr(23) = (0xE0 | ((audioPid >> 8) & 0x1F)).toByte
    arr(24) = (audioPid & 0xFF).toByte
    arr(25) = 0xF0.toByte // ES info length = 0
    arr(26) = 0x00.toByte
    // CRC (4 bytes at 27, 28, 29, 30)
    arr(27) = 0x00.toByte
    arr(28) = 0x00.toByte
    arr(29) = 0x00.toByte
    arr(30) = 0x00.toByte
    ByteString(arr)
  }

  def buildMediaPacket(pid: Int, cc: Int = 0): ByteString = {
    val arr = Array.fill[Byte](188)(0xAA.toByte)
    arr(0) = 0x47.toByte
    arr(1) = ((pid >> 8) & 0x1F).toByte
    arr(2) = (pid & 0xFF).toByte
    arr(3) = (0x10 | (cc & 0x0F)).toByte
    ByteString(arr)
  }

  def buildKeyframePacket(pid: Int, isH264: Boolean = false, isGop: Boolean = false): ByteString = {
    val arr = Array.fill[Byte](188)(0xAA.toByte)
    arr(0) = 0x47.toByte
    arr(1) = ((pid >> 8) & 0x1F).toByte
    arr(2) = (pid & 0xFF).toByte
    arr(3) = 0x10.toByte // payload only
    arr(4) = 0x00.toByte
    arr(5) = 0x00.toByte
    arr(6) = 0x01.toByte
    if (isH264) {
      arr(7) = 0x05.toByte // NAL unit type 5 (IDR slice)
    } else if (isGop) {
      arr(7) = 0xB8.toByte // MPEG-2 GOP Header (0xB8)
    } else {
      arr(7) = 0xB3.toByte // MPEG-2 Sequence Header (0xB3)
      arr(8) = 0x78.toByte // 1920 horizontal size
      arr(9) = 0x04.toByte // 1080 vertical size
      arr(10) = 0x38.toByte
      arr(11) = 0x12.toByte
      arr(12) = 0x34.toByte
      arr(13) = 0x56.toByte
      arr(14) = 0x78.toByte
      arr(15) = 0x9A.toByte
    }
    ByteString(arr)
  }

  def buildVideoPesPacket(
    pid: Int
  , pts: Long
  , dtsOpt: Option[Long] = None
  , pusi: Boolean = true
  , cc: Int = 0
  , isKeyframe: Boolean = false
  , sliceRow: Option[Int] = None
  ): ByteString = {
    val arr = Array.fill[Byte](188)(0xFF.toByte)
    arr(0) = 0x47.toByte
    val pusiBit = if (pusi) 0x40 else 0x00
    arr(1) = (pusiBit | ((pid >> 8) & 0x1F)).toByte
    arr(2) = (pid & 0xFF).toByte
    arr(3) = (0x10 | (cc & 0x0F)).toByte
    if (pusi) {
      arr(4) = 0x00.toByte
      arr(5) = 0x00.toByte
      arr(6) = 0x01.toByte
      arr(7) = 0xE0.toByte // video stream ID
      arr(8) = 0x00.toByte
      arr(9) = 0x00.toByte
      arr(10) = 0x80.toByte
      val ptsDtsFlags = if (dtsOpt.isDefined) 3 else 2
      arr(11) = ((ptsDtsFlags & 0x03) << 6).toByte
      val headerDataLen = if (dtsOpt.isDefined) 10 else 5
      arr(12) = headerDataLen.toByte
      FreezeFramePacer.writePtsDts(arr, 4, 188, pts, dtsOpt)
      val esOffset = 4 + 9 + headerDataLen
      if (isKeyframe) {
        arr(esOffset) = 0x00.toByte
        arr(esOffset + 1) = 0x00.toByte
        arr(esOffset + 2) = 0x01.toByte
        arr(esOffset + 3) = 0xB3.toByte
        arr(esOffset + 4) = 0x78.toByte
        arr(esOffset + 5) = 0x04.toByte
        arr(esOffset + 6) = 0x38.toByte
        arr(esOffset + 7) = 0x12.toByte
        arr(esOffset + 8) = 0x34.toByte
        arr(esOffset + 9) = 0x56.toByte
        arr(esOffset + 10) = 0x78.toByte
        arr(esOffset + 11) = 0x9A.toByte
      } else if (sliceRow.isDefined) {
        val row = sliceRow.get
        arr(esOffset) = 0x00.toByte
        arr(esOffset + 1) = 0x00.toByte
        arr(esOffset + 2) = 0x01.toByte
        arr(esOffset + 3) = (row & 0xFF).toByte
        arr(esOffset + 4) = 0x38.toByte
        arr(esOffset + 5) = 0x00.toByte
      }
    } else {
      if (sliceRow.isDefined) {
        val row = sliceRow.get
        arr(4) = 0x00.toByte
        arr(5) = 0x00.toByte
        arr(6) = 0x01.toByte
        arr(7) = (row & 0xFF).toByte
        arr(8) = 0x38.toByte
        arr(9) = 0x00.toByte
      }
    }
    ByteString(arr)
  }

  def buildAudioPesPacket(
    pid: Int
  , pts: Long
  , cc: Int = 0
  , withValidSyncword: Boolean = true
  ): ByteString = {
    val arr = Array.fill[Byte](188)(0xFF.toByte)
    arr(0) = 0x47.toByte
    arr(1) = (0x40 | ((pid >> 8) & 0x1F)).toByte // PUSI = 1
    arr(2) = (pid & 0xFF).toByte
    arr(3) = (0x10 | (cc & 0x0F)).toByte
    // PES header at offset 4
    arr(4) = 0x00.toByte
    arr(5) = 0x00.toByte
    arr(6) = 0x01.toByte
    arr(7) = 0xBD.toByte // AC-3 audio stream ID
    arr(8) = 0x00.toByte
    arr(9) = 0xE0.toByte // PES length
    arr(10) = 0x80.toByte
    arr(11) = 0x80.toByte // PTS only
    arr(12) = 5.toByte   // header data length = 5
    FreezeFramePacer.encodePtsBytes(arr, 13, 2, pts)
    val es = 4 + 9 + 5 // offset 18
    if (withValidSyncword) {
      arr(es) = 0x0B.toByte
      arr(es + 1) = 0x77.toByte
      arr(es + 2) = 0x00.toByte
      arr(es + 3) = 0x00.toByte
      arr(es + 4) = 0x04.toByte // fscod=0 (48kHz), frmsizecod=4
      arr(es + 5) = 0x40.toByte // bsid=8, bsmod=0
      arr(es + 6) = 0x40.toByte // acmod=2 (stereo)
    } else {
      arr(es) = 0xAA.toByte
      arr(es + 1) = 0xAA.toByte
    }
    ByteString(arr)
  }

  def buildAdtsAudioPesPacket(
    pid: Int
  , pts: Long
  , cc: Int = 0
  , withValidSyncword: Boolean = true
  ): ByteString = {
    val arr = Array.fill[Byte](188)(0xFF.toByte)
    arr(0) = 0x47.toByte
    arr(1) = (0x40 | ((pid >> 8) & 0x1F)).toByte
    arr(2) = (pid & 0xFF).toByte
    arr(3) = (0x10 | (cc & 0x0F)).toByte
    arr(4) = 0x00.toByte
    arr(5) = 0x00.toByte
    arr(6) = 0x01.toByte
    arr(7) = 0xC0.toByte // ADTS AAC audio stream ID
    arr(8) = 0x00.toByte
    arr(9) = 0x15.toByte
    arr(10) = 0x80.toByte
    arr(11) = 0x80.toByte
    arr(12) = 5.toByte
    FreezeFramePacer.encodePtsBytes(arr, 13, 2, pts)
    val es = 18
    if (withValidSyncword) {
      // 48 kHz Stereo AAC-LC ADTS header (freqIdx = 3 -> 1920 ticks/frame)
      arr(es) = 0xFF.toByte
      arr(es + 1) = 0xF1.toByte
      arr(es + 2) = 0x4C.toByte
      arr(es + 3) = 0x80.toByte
      arr(es + 4) = 0x01.toByte
      arr(es + 5) = 0xA1.toByte
      arr(es + 6) = 0x00.toByte
    } else {
      arr(es) = 0xAA.toByte
      arr(es + 1) = 0xAA.toByte
    }
    ByteString(arr)
  }

  def buildVideoPacketWithPcr(
    pid: Int
  , pcr: Long
  , cc: Int = 0
  , tei: Boolean = false
  ): ByteString = {
    val arr = Array.fill[Byte](188)(0xAA.toByte)
    arr(0) = 0x47.toByte
    val teiBit = if (tei) 0x80 else 0x00
    arr(1) = (teiBit | ((pid >> 8) & 0x1F)).toByte
    arr(2) = (pid & 0xFF).toByte
    arr(3) = (0x30 | (cc & 0x0F)).toByte // adaptation + payload
    arr(4) = 7.toByte // afLen = 7
    arr(5) = 0x10.toByte // PCR flag
    FreezeFramePacer.writePcrBase(arr, 0, pcr)
    ByteString(arr)
  }

  def withCc(packet: ByteString, cc: Int, pusi: Boolean = false): ByteString = {
    val arr = packet.toArray
    if (pusi) arr(1) = (arr(1) | 0x40).toByte
    arr(3) = ((arr(3) & 0xF0) | (cc & 0x0F)).toByte
    ByteString(arr)
  }
}

@RunWith(classOf[JUnitRunner])
class MpegTsSyncSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers {
  import MpegTsSyncSpec._

  "MpegTsSync" should {

    "construct a valid 188-byte MPEG-TS discontinuity packet" in {
      val packet = MpegTsSync.MPEGTS_DISCONTINUITY_PACKET
      val _ = packet.length shouldBe 188
      val _ = packet(0) shouldBe 0x47.toByte
      val _ = packet(1) shouldBe 0x1F.toByte
      val _ = packet(2) shouldBe 0xFF.toByte
      val _ = packet(3) shouldBe 0x20.toByte // Adaptation field only (0x20)
      val _ = packet(4) shouldBe 183.toByte  // Adaptation field length
      val _ = (packet(5) & 0x80) should not be 0 // discontinuity_indicator = 1
      packet(6) shouldBe 0xFF.toByte
    }

    "extract PMT PID from a valid PAT packet" in {
      val pat = buildPatPacket(0x0150).toArray
      val pmtPid = MpegTsSync.extractPmtPid(pat, 0)
      pmtPid shouldBe Some(0x0150)
    }

    "cache PAT and PMT packets from stream" in {
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val pat = buildPatPacket(0x0100)
      val pmt = buildPmtPacket(0x0100)
      val media = buildMediaPacket(0x0101)

      val stream = Source(List(pat, pmt, media))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.seq)
        .futureValue

      val _ = stream.length shouldBe 3
      val cached = cachedHeadersRef.get()
      val _ = cached.pat shouldBe Some(pat)
      cached.pmt shouldBe Some(pmt)
    }

    "reassemble split packets and update cache" in {
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val pat = buildPatPacket(0x0100)
      val chunk1 = pat.take(90)
      val chunk2 = pat.drop(90)

      val stream = Source(List(chunk1, chunk2))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = stream.length shouldBe 188
      val cached = cachedHeadersRef.get()
      cached.pat shouldBe Some(pat)
    }

    "prime client source with cached PAT, PMT, and discontinuity packet" in {
      val pat = buildPatPacket(0x0100)
      val pmt = buildPmtPacket(0x0100)
      val cached = MpegTsSync.CachedHeaders(Some(pat), Some(pmt))
      val cachedRef = new AtomicReference(cached)

      val media = buildKeyframePacket(0x0101, isH264 = false)
      val hubSource = Source.single(media)

      val primed = MpegTsSync.primeClientSource(hubSource, cachedRef)
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      // Primed source should contain: Discontinuity (188) + PAT (188) + PMT (188) + Media (188) = 752 bytes
      val _ = primed.length shouldBe (188 * 4)
      val _ = primed.take(188) shouldBe MpegTsSync.MPEGTS_DISCONTINUITY_PACKET
      val _ = primed.slice(188, 376) shouldBe pat
      val _ = primed.slice(376, 564) shouldBe pmt
      primed.drop(564) shouldBe media
    }

    "not prepend headers if cache is empty" in {
      val emptyRef = new AtomicReference(MpegTsSync.CachedHeaders())
      val media = buildKeyframePacket(0x0101, isH264 = false)
      val hubSource = Source.single(media)

      val primed = MpegTsSync.primeClientSource(hubSource, emptyRef)
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      primed shouldBe media
    }

    "gate client attach on an I-frame when cache is empty and drop mid-GOP video packets" in {
      val videoPid = 0x0101
      val emptyRef = new AtomicReference(MpegTsSync.CachedHeaders())

      val midGopArr = buildMediaPacket(videoPid).toArray
      midGopArr(4) = 0x11.toByte
      val midGop = ByteString(midGopArr)

      val keyframe = buildKeyframePacket(videoPid, isH264 = false)

      val postKeyframeArr = buildMediaPacket(videoPid, cc = 1).toArray
      postKeyframeArr(4) = 0x22.toByte
      val postKeyframe = ByteString(postKeyframeArr)

      val hubSource = Source(List(midGop, keyframe, postKeyframe))

      val primed = MpegTsSync.primeClientSource(hubSource, emptyRef)
        .runWith(Sink.seq)
        .futureValue

      val allBytes = primed.foldLeft(ByteString.empty)(_ ++ _)
      val _ = allBytes.length shouldBe (188 * 2)
      val _ = allBytes.containsSlice(keyframe) shouldBe true
      val _ = allBytes.containsSlice(postKeyframe) shouldBe true
      allBytes.containsSlice(midGop) shouldBe false
    }

    "gate client attach on an I-frame, dropping mid-GOP video packets until sequence header arrives" in {
      val videoPid = 0x0101
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacket(pmtPid = 0x0100, pcrPid = 0x0100, videoPid = videoPid)
      val cached = MpegTsSync.CachedHeaders(Some(pat), Some(pmt), Some(0x0100), Some(videoPid))
      val cachedRef = new AtomicReference(cached)

      val midGop1Arr = buildMediaPacket(videoPid).toArray
      midGop1Arr(4) = 0x11.toByte
      val midGop1 = ByteString(midGop1Arr)

      val midGop2Arr = buildMediaPacket(videoPid).toArray
      midGop2Arr(4) = 0x22.toByte
      val midGop2 = ByteString(midGop2Arr)

      val keyframe = buildKeyframePacket(videoPid, isH264 = false)

      val postKeyframeArr = buildMediaPacket(videoPid, cc = 1).toArray
      postKeyframeArr(4) = 0x33.toByte
      val postKeyframe = ByteString(postKeyframeArr)
      val hubSource = Source(List(midGop1, midGop2, keyframe, postKeyframe))

      val primed = MpegTsSync.primeClientSource(hubSource, cachedRef)
        .runWith(Sink.seq)
        .futureValue

      val allBytes = primed.foldLeft(ByteString.empty)(_ ++ _)
      val syncPrefixLen = cached.syncPrefix.length
      val _ = allBytes.length shouldBe (syncPrefixLen + 188 * 2)
      val _ = allBytes.containsSlice(keyframe) shouldBe true
      val _ = allBytes.containsSlice(postKeyframe) shouldBe true
      val _ = allBytes.containsSlice(midGop1) shouldBe false
      val _ = allBytes.containsSlice(midGop2) shouldBe false

      // First video packet immediately following prefix must begin with sequence header
      val firstVideoPacket = allBytes.slice(syncPrefixLen, syncPrefixLen + 188)
      val _ = firstVideoPacket shouldBe keyframe
      firstVideoPacket.slice(4, 8) shouldBe ByteString(0x00, 0x00, 0x01, 0xB3.toByte)
    }

    "emit only packet-aligned chunks starting with 0x47 when receiving arbitrary chunk sizes" in {
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val pat = buildPatPacket(0x0100)
      val pmt = buildPmtPacket(0x0100)
      val media1 = buildMediaPacket(0x0101, cc = 0)
      val media2 = buildMediaPacket(0x0101, cc = 1)
      val allBytes = pat ++ pmt ++ media1 ++ media2

      val chunk1 = allBytes.slice(0, 100)
      val chunk2 = allBytes.slice(100, 300)
      val chunk3 = allBytes.slice(300, 550)
      val chunk4 = allBytes.slice(550, 752)

      val emittedChunks = Source(List(chunk1, chunk2, chunk3, chunk4))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.seq)
        .futureValue

      emittedChunks.foreach { chunk =>
        val _ = (chunk.length % 188) shouldBe 0
        val _ = chunk(0) shouldBe 0x47.toByte
      }
      val totalBytes = emittedChunks.foldLeft(ByteString.empty)(_ ++ _)
      totalBytes shouldBe allBytes
    }

    "strip leading non-sync bytes before emitting" in {
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val pat = buildPatPacket(0x0100)
      val junk = ByteString(Array[Byte](0x01, 0x02, 0x03, 0x04, 0x05))

      val stream = Source(List(junk ++ pat))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = stream shouldBe pat
      val _ = stream.length shouldBe 188
      stream(0) shouldBe 0x47.toByte
    }

    "construct a valid 188-byte MPEG-TS null packet" in {
      val packet = MpegTsSync.MPEGTS_NULL_PACKET
      val _ = packet.length shouldBe 188
      val _ = packet(0) shouldBe 0x47.toByte
      val _ = packet(1) shouldBe 0x1F.toByte // PID high 5 bits (0x1F)
      val _ = packet(2) shouldBe 0xFF.toByte // PID low 8 bits (0xFF) -> PID = 0x1FFF
      val _ = packet(3) shouldBe 0x10.toByte // payload only (0x10), CC = 0
      packet.drop(4).forall(_ == 0xFF.toByte) shouldBe true
    }

    "generate preRollNullChunk with correct packet count and size" in {
      val chunk = MpegTsSync.preRollNullChunk(7)
      val _ = chunk.length shouldBe (188 * 7)
      (0 until 7).foreach { i =>
        val _ = chunk(i * 188) shouldBe 0x47.toByte
        val _ = chunk(i * 188 + 1) shouldBe 0x1F.toByte
        val _ = chunk(i * 188 + 2) shouldBe 0xFF.toByte
      }
    }

    "not throw ArrayIndexOutOfBoundsException when non-sync bytes occur near end of buffer" in {
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val pat = buildPatPacket(0x0100)
      // Build a chunk of 34,780 bytes (matching the exact crash size from production logs: 185 packets = 34,780 bytes)
      val numPackets = 185
      val fullLen = numPackets * 188
      val buf = Array.fill[Byte](fullLen)(0xAA.toByte)
      // Put valid PAT at the start
      System.arraycopy(pat.toArray, 0, buf, 0, 188)
      // Corrupt the packet boundary near the end and place a lone 0x47 at the very last byte (fullLen - 1)
      buf(fullLen - 1) = 0x47.toByte

      val emitted = Source.single(ByteString(buf))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.seq)
        .futureValue

      val _ = emitted.nonEmpty shouldBe true
      cachedHeadersRef.get().pat shouldBe Some(pat)
    }

    "withPreRollKeepAlive should emit zero null packets when realSourceFuture is already completed" in {
      val media = buildMediaPacket(0x0101)
      val realSourceFut = Future.successful(Source.single(media))

      val stream = MpegTsSync.withPreRollKeepAlive(realSourceFut, interval = 50.millis, chunkPackets = 1)
        .runWith(Sink.seq)
        .futureValue

      // Should contain only the media packet, with 0 null packets
      val _ = stream.length shouldBe 1
      stream.head shouldBe media
    }

    "withPreRollKeepAlive should switch from pre-roll null chunks directly to the real source" in {
      given scala.concurrent.ExecutionContext = system.executionContext
      val media = buildMediaPacket(0x0101)
      val promise = Promise[Source[ByteString, NotUsed]]()

      val compositeSource = MpegTsSync.withPreRollKeepAlive(promise.future, interval = 20.millis, chunkPackets = 1)
      val streamFut = compositeSource.runWith(Sink.seq)

      val _ = system.classicSystem.scheduler.scheduleOnce(50.millis, new Runnable {
        override def run(): Unit = promise.success(Source.single(media))
      })

      val emitted = streamFut.futureValue
      val _ = emitted.length should be >= 2
      val _ = emitted.last shouldBe media
      val earlier = emitted.init
      earlier.foreach { chunk =>
        val _ = chunk shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      }
    }

    "alignPackets should emit only whole 188-byte packets and maintain alignment across chunk splits" in {
      val packet1 = buildMediaPacket(0x0101)
      val packet2 = buildMediaPacket(0x0102)
      val packet3 = buildMediaPacket(0x0103)
      val allThree = packet1 ++ packet2 ++ packet3

      val c1 = allThree.take(100)
      val c2 = allThree.slice(100, 400)
      val c3 = allThree.drop(400)

      val result = Source(List(c1, c2, c3))
        .via(MpegTsSync.alignPackets)
        .runWith(Sink.seq)
        .futureValue

      val combined = result.foldLeft(ByteString.empty)(_ ++ _)
      val _ = combined.length shouldBe (188 * 3)
      val _ = combined shouldBe allThree
      result.foreach { chunk =>
        val _ = (chunk.length % 188) shouldBe 0
      }
    }

    "alignPackets should drop trailing partial packets on completion" in {
      val packet = buildMediaPacket(0x0101)
      val trailing = ByteString(Array.fill[Byte](50)(0xAA.toByte))

      val result = Source(List(packet ++ trailing))
        .via(MpegTsSync.alignPackets)
        .runWith(Sink.seq)
        .futureValue

      val combined = result.foldLeft(ByteString.empty)(_ ++ _)
      combined shouldBe packet
    }

    "alignPackets should produce no elements for empty chunks" in {
      val result = Source(List(ByteString.empty, ByteString.empty))
        .via(MpegTsSync.alignPackets)
        .runWith(Sink.seq)
        .futureValue

      result shouldBe empty
    }

    "cacheFlow should invoke onHeadersUpdated callback when headers are detected" in {
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val callbackHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val pat = buildPatPacket(0x0100)
      val pmt = buildPmtPacket(0x0100)
      val media = buildMediaPacket(0x0101)

      val stream = Source(List(pat, pmt, media))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef, updated => callbackHeadersRef.set(updated)))
        .runWith(Sink.seq)
        .futureValue

      val _ = stream.length shouldBe 3
      val cached = cachedHeadersRef.get()
      val fromCallback = callbackHeadersRef.get()
      val _ = cached.pat shouldBe Some(pat)
      val _ = cached.pmt shouldBe Some(pmt)
      val _ = fromCallback.pat shouldBe Some(pat)
      fromCallback.pmt shouldBe Some(pmt)
    }

    "withPreRollKeepAlive should fail stream when realSourceFuture fails" in {
      given scala.concurrent.ExecutionContext = system.executionContext
      val expectedError = new RuntimeException("Tuner failed to lock")
      val promise = Promise[Source[ByteString, NotUsed]]()

      val compositeSource = MpegTsSync.withPreRollKeepAlive(promise.future, interval = 50.millis, chunkPackets = 1)
      val streamFut = compositeSource.runWith(Sink.seq)

      val _ = system.classicSystem.scheduler.scheduleOnce(80.millis, new Runnable {
        override def run(): Unit = promise.failure(expectedError)
      })

      val failure = streamFut.failed.futureValue
      failure.getMessage shouldBe "Tuner failed to lock"
    }

    "drop non-sync bytes in the middle of stream and maintain strict 188-byte packet alignment" in {
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val pat = buildPatPacket(0x0100)
      val pmt = buildPmtPacket(0x0100)
      val media = buildMediaPacket(0x0101)
      val junk1 = ByteString(Array[Byte](0x11, 0x22, 0x33, 0x44, 0x55))
      val junk2 = ByteString(Array[Byte](0x66.toByte, 0x77.toByte, 0x88.toByte))

      val combined = pat ++ junk1 ++ pmt ++ junk2 ++ media
      val stream = Source.single(combined)
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.seq)
        .futureValue

      val total = stream.foldLeft(ByteString.empty)(_ ++ _)
      val _ = total.length shouldBe (188 * 3)
      (0 until 3).foreach { i =>
        val _ = total(i * 188) shouldBe 0x47.toByte
      }
      val _ = total.slice(0, 188) shouldBe pat
      val _ = total.slice(188, 376) shouldBe pmt
      total.slice(376, 564) shouldBe media
    }

    "replace TEI-corrupted packets with MPEG-TS null packets in cacheFlow" in {
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val tei = {
        val arr = Array.fill[Byte](188)(0x55.toByte)
        arr(0) = 0x47.toByte
        arr(1) = 0x81.toByte // TEI = 1
        arr(2) = 0x00.toByte
        arr(3) = 0x10.toByte
        ByteString(arr)
      }
      val media = buildMediaPacket(0x0101)

      val stream = Source.single(tei ++ media)
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = stream.length shouldBe (188 * 2)
      val _ = stream.slice(0, 188) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      stream.slice(188, 376) shouldBe media
    }

    "validate packet headers correctly in isValidPacketHeader" in {
      val validPacket = buildMediaPacket(0x0101).toArray
      val _ = MpegTsSync.isValidPacketHeader(validPacket, 0, validPacket.length) shouldBe true

      // Invalid sync byte
      val badSync = validPacket.clone()
      badSync(0) = 0x00.toByte
      val _ = MpegTsSync.isValidPacketHeader(badSync, 0, badSync.length) shouldBe false

      // Invalid afc = 0
      val badAfc = validPacket.clone()
      badAfc(3) = (badAfc(3) & 0xCF).toByte // clears bits 4 and 5
      val _ = MpegTsSync.isValidPacketHeader(badAfc, 0, badAfc.length) shouldBe false

      // Out of bounds / short buffer
      val _ = MpegTsSync.isValidPacketHeader(validPacket, 0, 100) shouldBe false
      val _ = MpegTsSync.isValidPacketHeader(validPacket, -1, validPacket.length) shouldBe false

      // afc = 2 (adaptation field only) with valid length
      val afc2Valid = validPacket.clone()
      afc2Valid(3) = ((afc2Valid(3) & 0xCF) | 0x20).toByte
      afc2Valid(4) = 183.toByte
      val _ = MpegTsSync.isValidPacketHeader(afc2Valid, 0, afc2Valid.length) shouldBe true

      // afc = 2 with invalid length (> 183)
      val afc2Invalid = validPacket.clone()
      afc2Invalid(3) = ((afc2Invalid(3) & 0xCF) | 0x20).toByte
      afc2Invalid(4) = 184.toByte
      val _ = MpegTsSync.isValidPacketHeader(afc2Invalid, 0, afc2Invalid.length) shouldBe false

      // afc = 3 (adaptation field + payload) with valid length
      val afc3Valid = validPacket.clone()
      afc3Valid(3) = ((afc3Valid(3) & 0xCF) | 0x30).toByte
      afc3Valid(4) = 182.toByte
      val _ = MpegTsSync.isValidPacketHeader(afc3Valid, 0, afc3Valid.length) shouldBe true

      // afc = 3 with invalid length (> 182)
      val afc3Invalid = validPacket.clone()
      afc3Invalid(3) = ((afc3Invalid(3) & 0xCF) | 0x30).toByte
      afc3Invalid(4) = 183.toByte
      val _ = MpegTsSync.isValidPacketHeader(afc3Invalid, 0, afc3Invalid.length) shouldBe false

      // Scrambled packets (TSC != 0) should be rejected
      val scrambled = validPacket.clone()
      scrambled(3) = (scrambled(3) | 0x80).toByte
      val _ = MpegTsSync.isValidPacketHeader(scrambled, 0, scrambled.length) shouldBe false

      // Reserved PIDs (0x0002 to 0x000F) should be rejected
      val reservedPid = validPacket.clone()
      reservedPid(1) = 0x00.toByte
      reservedPid(2) = 0x05.toByte
      MpegTsSync.isValidPacketHeader(reservedPid, 0, reservedPid.length) shouldBe false
    }

    "find next sync position accurately in findNextSync" in {
      val packet = buildMediaPacket(0x0101).toArray
      val junk = Array[Byte](0x01, 0x02, 0x03, 0x04)
      val combined = junk ++ packet

      val _ = MpegTsSync.findNextSync(combined, 0, combined.length) shouldBe 4
      MpegTsSync.findNextSync(junk, 0, junk.length) shouldBe -1
    }

    "reject false sync in payload when multi-packet consecutive headers are present in findNextSync" in {
      val p1 = buildMediaPacket(0x0101).toArray
      val p2 = buildMediaPacket(0x0101).toArray
      val junkPrefix = Array.fill[Byte](50)(0xAA.toByte)
      // Inject a false sync byte 0x47 with valid afc (payload only) inside junkPrefix at offset 20
      junkPrefix(20) = 0x47.toByte
      junkPrefix(21) = 0x01.toByte // PID 0x0100
      junkPrefix(22) = 0x00.toByte
      junkPrefix(23) = 0x10.toByte // afc = 1 (payload only), TSC = 0, CC = 0

      val combined = junkPrefix ++ p1 ++ p2
      // junkPrefix is 50 bytes, so real packet p1 starts at offset 50, followed by p2 at 50 + 188 = 238
      // Offset 20 has a valid single header, but offset 20 + 188 = 208 is inside p1 and NOT a valid header
      // findNextSync should reject offset 20 and lock onto offset 50
      val found = MpegTsSync.findNextSync(combined, 0, combined.length)
      val _ = found shouldBe 50

      // If we scan starting at offset 21, it should also find offset 50
      MpegTsSync.findNextSync(combined, 21, combined.length) shouldBe 50
    }

    "construct a valid 188-byte discontinuity packet for a custom PID" in {
      val packet = MpegTsSync.discontinuityPacket(0x0105)
      val _ = packet.length shouldBe 188
      val _ = packet(0) shouldBe 0x47.toByte
      val pid = ((packet(1) & 0x1F) << 8) | (packet(2) & 0xFF)
      val _ = pid shouldBe 0x0105
      val _ = packet(3) shouldBe 0x20.toByte
      val _ = packet(4) shouldBe 183.toByte
      val _ = (packet(5) & 0x80) should not be 0
      packet(5) shouldBe 0x80.toByte
    }

    "construct a valid 188-byte discontinuity packet for a custom PID with custom CC" in {
      val packet = MpegTsSync.discontinuityPacket(0x0105, 11)
      val _ = packet.length shouldBe 188
      val _ = packet(0) shouldBe 0x47.toByte
      val pid = ((packet(1) & 0x1F) << 8) | (packet(2) & 0xFF)
      val _ = pid shouldBe 0x0105
      val _ = packet(3) shouldBe 0x2B.toByte
      val _ = packet(4) shouldBe 183.toByte
      val _ = (packet(5) & 0x80) should not be 0
      packet(5) shouldBe 0x80.toByte
    }

    "extract PCR PID and Video PID from PMT packet in extractPmtStreamPids" in {
      val pmt = buildFullPmtPacket(pmtPid = 0x0100, pcrPid = 0x0100, videoPid = 0x0101).toArray
      val pids = MpegTsSync.extractPmtStreamPids(pmt, 0)
      val _ = pids should not be None
      val _ = pids.get.pcrPid shouldBe Some(0x0100)
      pids.get.videoPid shouldBe Some(0x0101)
    }

    "include video and PCR discontinuity packets in CachedHeaders.syncPrefix when available" in {
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacket(pmtPid = 0x0100, pcrPid = 0x0100, videoPid = 0x0101)
      val cached = MpegTsSync.CachedHeaders(
        pat = Some(pat)
      , pmt = Some(pmt)
      , pcrPid = Some(0x0100)
      , videoPid = Some(0x0101)
      )

      val prefix = cached.syncPrefix
      // Should have: Video Disc (188) + Null Disc (188) + PAT (188) + PMT (188) = 752 bytes (since PCR PID == Video PID is false, Video + PCR + Null = 5 * 188 = 940 bytes)
      val _ = prefix.length shouldBe (188 * 5)
      val videoDisc = prefix.take(188)
      val _ = (((videoDisc(1) & 0x1F) << 8) | (videoDisc(2) & 0xFF)) shouldBe 0x0101
      val _ = (videoDisc(5) & 0x80) should not be 0

      val pcrDisc = prefix.slice(188, 376)
      val _ = (((pcrDisc(1) & 0x1F) << 8) | (pcrDisc(2) & 0xFF)) shouldBe 0x0100
      val _ = (pcrDisc(5) & 0x80) should not be 0

      val nullDisc = prefix.slice(376, 564)
      val _ = nullDisc shouldBe MpegTsSync.MPEGTS_DISCONTINUITY_PACKET

      val _ = prefix.slice(564, 752) shouldBe pat
      prefix.slice(752, 940) shouldBe pmt
    }

    "cacheFlow should populate pcrPid and videoPid from full PMT packet" in {
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacket(pmtPid = 0x0100, pcrPid = 0x0100, videoPid = 0x0101)
      val media = buildMediaPacket(0x0101)

      val _ = Source(List(pat, pmt, media))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.seq)
        .futureValue

      val cached = cachedHeadersRef.get()
      val _ = cached.pat shouldBe Some(pat)
      val _ = cached.pmt shouldBe Some(pmt)
      val _ = cached.pcrPid shouldBe Some(0x0100)
      cached.videoPid shouldBe Some(0x0101)
    }

    "hasKeyframeHeader should detect MPEG-2 sequence and GOP headers as well as H.264 IDR and SPS" in {
      val mpeg2Seq = Array[Byte](0x00, 0x00, 0x01, 0xB3.toByte, 0x10, 0x20)
      val _ = MpegTsSync.hasKeyframeHeader(mpeg2Seq, 0, mpeg2Seq.length) shouldBe true

      val mpeg2Gop = Array[Byte](0x00, 0x00, 0x01, 0xB8.toByte, 0x00, 0x08)
      val _ = MpegTsSync.hasKeyframeHeader(mpeg2Gop, 0, mpeg2Gop.length) shouldBe true

      val h264Idr = Array[Byte](0x00, 0x00, 0x01, 0x05, 0x88.toByte)
      val _ = MpegTsSync.hasKeyframeHeader(h264Idr, 0, h264Idr.length) shouldBe true

      val h264Sps = Array[Byte](0x00, 0x00, 0x01, 0x07, 0x4D.toByte)
      val _ = MpegTsSync.hasKeyframeHeader(h264Sps, 0, h264Sps.length) shouldBe true

      val nonKey = Array[Byte](0x00, 0x00, 0x01, 0x01, 0x99.toByte)
      MpegTsSync.hasKeyframeHeader(nonKey, 0, nonKey.length) shouldBe false
    }

    "alignToIFrame should drop video packets until MPEG-2 sequence header arrives" in {
      val videoPid = 0x0101
      val nonKey1 = buildMediaPacket(videoPid)
      val nonKey2 = buildMediaPacket(videoPid)
      val key = buildKeyframePacket(videoPid, isH264 = false, isGop = false)
      val postKey = buildMediaPacket(videoPid)

      val result = Source(List(nonKey1, nonKey2, key, postKey))
        .via(MpegTsSync.alignToIFrame(Some(videoPid)))
        .runWith(Sink.seq)
        .futureValue

      result shouldBe Seq(key, postKey)
    }

    "alignToIFrame should drop video packets until MPEG-2 GOP header arrives" in {
      val videoPid = 0x0101
      val nonKey = buildMediaPacket(videoPid)
      val key = buildKeyframePacket(videoPid, isH264 = false, isGop = true)
      val postKey = buildMediaPacket(videoPid)

      val result = Source(List(nonKey, key, postKey))
        .via(MpegTsSync.alignToIFrame(Some(videoPid)))
        .runWith(Sink.seq)
        .futureValue

      result shouldBe Seq(key, postKey)
    }

    "alignToIFrame should drop video packets until H.264 IDR slice arrives" in {
      val videoPid = 0x0102
      val nonKey = buildMediaPacket(videoPid)
      val key = buildKeyframePacket(videoPid, isH264 = true)
      val postKey = buildMediaPacket(videoPid)

      val result = Source(List(nonKey, key, postKey))
        .via(MpegTsSync.alignToIFrame(Some(videoPid)))
        .runWith(Sink.seq)
        .futureValue

      result shouldBe Seq(key, postKey)
    }

    "alignToIFrame should preserve PAT and PMT packets and detect videoPid dynamically" in {
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacket(pmtPid = 0x0100, pcrPid = 0x0100, videoPid = 0x0101)
      val nonKey = buildMediaPacket(0x0101)
      val key = buildKeyframePacket(0x0101, isH264 = false)

      val result = Source(List(pat, pmt, nonKey, key))
        .via(MpegTsSync.alignToIFrame(None))
        .runWith(Sink.seq)
        .futureValue

      result shouldBe Seq(pat, pmt, key)
    }

    "alignToIFrame should fail open when maxDroppedPackets is exceeded" in {
      val videoPid = 0x0101
      val nonKeyPackets = (1 to 4).map { i =>
        val arr = buildMediaPacket(videoPid).toArray
        arr(1) = (arr(1) | 0x40).toByte
        arr(4) = i.toByte
        ByteString(arr)
      }.toList

      val result = Source(nonKeyPackets)
        .via(MpegTsSync.alignToIFrame(Some(videoPid), maxDroppedPackets = 2))
        .runWith(Sink.seq)
        .futureValue

      result shouldBe Seq(nonKeyPackets(2), nonKeyPackets(3))
    }

    "hasKeyframeHeader should reject MPEG-2 vertical slice codes when videoStreamType is MPEG-2" in {
      // Slice codes 0x05, 0x07, 0x25, 0x27 have (code & 0x1F) == 5 or 7, which collide with H.264 IDR/SPS
      val mpeg2Slice05 = Array[Byte](0x00, 0x00, 0x01, 0x05, 0x88.toByte)
      val mpeg2Slice25 = Array[Byte](0x00, 0x00, 0x01, 0x25, 0x88.toByte)
      val mpeg2Slice27 = Array[Byte](0x00, 0x00, 0x01, 0x27, 0x88.toByte)
      val mpeg2Slice85 = Array[Byte](0x00, 0x00, 0x01, 0x85.toByte, 0x88.toByte)

      val _ = MpegTsSync.hasKeyframeHeader(mpeg2Slice05, 0, mpeg2Slice05.length, Some(0x02)) shouldBe false
      val _ = MpegTsSync.hasKeyframeHeader(mpeg2Slice25, 0, mpeg2Slice25.length, Some(0x02)) shouldBe false
      val _ = MpegTsSync.hasKeyframeHeader(mpeg2Slice27, 0, mpeg2Slice27.length, Some(0x02)) shouldBe false
      // 0x85 has forbidden_zero_bit == 1, so it is rejected even when videoStreamType is None
      val _ = MpegTsSync.hasKeyframeHeader(mpeg2Slice85, 0, mpeg2Slice85.length, None) shouldBe false

      val mpeg2Seq = Array[Byte](0x00, 0x00, 0x01, 0xB3.toByte, 0x10, 0x20)
      MpegTsSync.hasKeyframeHeader(mpeg2Seq, 0, mpeg2Seq.length, Some(0x02)) shouldBe true
    }

    "extractPmtStreamPids and CachedHeaders.syncPrefix should include audio PIDs" in {
      val arr = buildFullPmtPacket(pmtPid = 0x0100, pcrPid = 0x0101, videoPid = 0x0101).toArray
      // Extend section_length by 5 bytes (from 18 = 0x12 to 23 = 0x17) to add an AC-3 (0x81) audio stream on PID 0x0102
      arr(7) = 0x17.toByte
      arr(22) = 0x81.toByte // stream_type = 0x81 (ATSC AC-3)
      arr(23) = 0xE1.toByte // PID 0x0102
      arr(24) = 0x02.toByte
      arr(25) = 0xF0.toByte // ES info length = 0
      arr(26) = 0x00.toByte
      val pmtWithAudio = ByteString(arr)

      val pids = MpegTsSync.extractPmtStreamPids(pmtWithAudio.toArray, 0)
      val _ = pids shouldBe defined
      val _ = pids.get.videoPid shouldBe Some(0x0101)
      val _ = pids.get.videoStreamType shouldBe Some(0x02)
      val _ = pids.get.audioPids shouldBe Seq(0x0102)
      val _ = pids.get.audioStreamTypes shouldBe Map(0x0102 -> 0x81)

      val pat = buildPatPacket(0x0100)
      val cached = MpegTsSync.CachedHeaders(
        pat = Some(pat)
      , pmt = Some(pmtWithAudio)
      , pcrPid = Some(0x0101)
      , videoPid = Some(0x0101)
      , videoStreamType = Some(0x02)
      , audioPids = Seq(0x0102)
      , audioStreamTypes = Map(0x0102 -> 0x81)
      )
      val prefix = cached.syncPrefix
      // Video Disc (0x0101) + Audio Disc (0x0102) + Null Disc (0x1FFF) + PAT + PMT = 5 * 188
      val _ = prefix.length shouldBe (188 * 5)
      val audioDisc = prefix.slice(188, 376)
      val _ = (((audioDisc(1) & 0x1F) << 8) | (audioDisc(2) & 0xFF)) shouldBe 0x0102
      (audioDisc(5) & 0x80) should not be 0
    }

    "alignToIFrame should gate post-alignment audio packets on PUSI=1 and ignore MPEG-2 slice codes" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      // MPEG-2 P-frame with slice code 0x25 (which would falsely match H.264 IDR if not codec-aware)
      val falseMpeg2Slice = {
        val a = buildMediaPacket(videoPid).toArray
        a(4) = 0x00.toByte
        a(5) = 0x00.toByte
        a(6) = 0x01.toByte
        a(7) = 0x25.toByte
        ByteString(a)
      }
      val realMpeg2Key = buildKeyframePacket(videoPid, isH264 = false, isGop = false)
      val midPesAudio = buildMediaPacket(audioPid) // PUSI = 0
      val pusiAudio = {
        val a = buildMediaPacket(audioPid).toArray
        a(1) = (a(1) | 0x40).toByte // PUSI = 1
        ByteString(a)
      }
      val nextMidPesAudio = buildMediaPacket(audioPid) // PUSI = 0 after audio is aligned

      val result = Source(List(falseMpeg2Slice, realMpeg2Key, midPesAudio, pusiAudio, nextMidPesAudio))
        .via(
          MpegTsSync.alignToIFrame(
            videoPid = Some(videoPid)
          , videoStreamType = Some(0x02)
          , audioPids = Seq(audioPid)
          )
        )
        .runWith(Sink.seq)
        .futureValue

      result shouldBe Seq(realMpeg2Key, pusiAudio, nextMidPesAudio)
    }

    "cacheFlow should replace TEI-corrupted packet and subsequent PUSI=0 packets on that PID with null packets until PUSI=1" in {
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val pid = 0x0101
      val teiOnPid = {
        val arr = buildMediaPacket(pid).toArray
        arr(1) = (arr(1) | 0x80).toByte // TEI = 1
        ByteString(arr)
      }
      val midPesContinuation = buildMediaPacket(pid) // PUSI = 0 on same PID
      val otherPidPacket = buildMediaPacket(0x0102)  // unaffected PID
      val nextPesStart = {
        val arr = buildMediaPacket(pid).toArray
        arr(1) = (arr(1) | 0x40).toByte // PUSI = 1 on same PID
        ByteString(arr)
      }

      val out = Source.single(teiOnPid ++ midPesContinuation ++ otherPidPacket ++ nextPesStart)
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = out.length shouldBe (188 * 4)
      val _ = out.slice(0, 188) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = out.slice(188, 376) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = out.slice(376, 564) shouldBe otherPidPacket
      out.slice(564, 752) shouldBe nextPesStart
    }

    "cacheFlow should recover video on CC jump at next PES start without dropping the whole GOP, rewriting CC continuously" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(
          videoPid = Some(videoPid)
        , videoStreamType = Some(0x02)
        , audioPids = Seq(audioPid)
        , audioStreamTypes = Map(audioPid -> 0x81)
        )
      )

      val cleanVideo1 = buildKeyframePacket(videoPid, isH264 = false, isGop = false)
      // Sudden CC jump inside the video GOP with PUSI = 0 and no slice start code
      val ccJumpVideo = withCc(buildMediaPacket(videoPid), cc = 5, pusi = false)
      // Subsequent P-frame (PUSI = 1 with valid PES start code 00 00 01 E0) within the same GOP
      val pFrameVideo = buildVideoPesPacket(videoPid, pts = 93003L, pusi = true, cc = 6, isKeyframe = false)
      // Clean audio packet with valid AC-3 syncword
      val cleanAudio = buildAudioPesPacket(audioPid, pts = 93003L, cc = 1, withValidSyncword = true)
      // Next video packet continuing after recovery
      val postRecoveryVideo = buildVideoPesPacket(videoPid, pts = 96006L, pusi = true, cc = 7, isKeyframe = false)

      val input = cleanVideo1 ++ ccJumpVideo ++ pFrameVideo ++ cleanAudio ++ postRecoveryVideo

      val out = Source.single(input)
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      // Outbound stream:
      // 0: cleanVideo1 (videoPid, outbound CC = 0)
      // 1: MPEGTS_NULL_PACKET (ccJumpVideo replaced by null packet)
      // 2: pFrameVideo (recovered immediately on PES start code 00 00 01 E0 without dropping whole GOP! Outbound CC = 1, no discontinuity packet!)
      // 3: cleanAudio (audioPid, outbound CC = 0)
      // 4: postRecoveryVideo (videoPid, outbound CC = 2)
      val _ = out.length shouldBe (188 * 5)
      val _ = (out(3) & 0x0F) shouldBe 0 // cleanVideo1 CC = 0
      val _ = out.slice(188, 376) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = (((out(376 + 1) & 0x1F) << 8) | (out(376 + 2) & 0xFF)) shouldBe videoPid
      val _ = (out(376 + 3) & 0x0F) shouldBe 1 // pFrameVideo CC = 1
      val _ = (((out(564 + 1) & 0x1F) << 8) | (out(564 + 2) & 0xFF)) shouldBe audioPid
      val _ = (out(564 + 3) & 0x0F) shouldBe 0 // cleanAudio CC = 0
      val _ = (((out(752 + 1) & 0x1F) << 8) | (out(752 + 2) & 0xFF)) shouldBe videoPid
      val _ = (out(752 + 3) & 0x0F) shouldBe 2 // postRecoveryVideo CC = 2
      out.containsSlice(MpegTsSync.discontinuityPacket(videoPid, 6)) shouldBe false
    }

    "cacheFlow should scrub PUSI=0 audio packets after a CC jump and gate until PUSI=1 with valid syncword" in {
      val audioPid = 0x0102
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(
          videoPid = Some(0x0101)
        , audioPids = Seq(audioPid)
        , audioStreamTypes = Map(audioPid -> 0x81)
        )
      )

      val audio1 = buildAudioPesPacket(audioPid, pts = 90000L, cc = 2, withValidSyncword = true)
      // CC jump mid-PES
      val audioCcJumpMidPes = withCc(buildMediaPacket(audioPid), cc = 6, pusi = false)
      // Trailing mid-PES
      val audioTrailingMidPes = withCc(buildMediaPacket(audioPid), cc = 7, pusi = false)
      // Next PES packet with valid AC-3 syncword
      val audioNextPes = buildAudioPesPacket(audioPid, pts = 92880L, cc = 8, withValidSyncword = true)

      val out = Source.single(audio1 ++ audioCcJumpMidPes ++ audioTrailingMidPes ++ audioNextPes)
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = out.length shouldBe (188 * 4)
      val _ = (out(3) & 0x0F) shouldBe 0 // audio1 rewritten CC = 0
      val _ = out.slice(188, 376) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = out.slice(376, 564) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = (((out(564 + 1) & 0x1F) << 8) | (out(564 + 2) & 0xFF)) shouldBe audioPid
      (out(564 + 3) & 0x0F) shouldBe 1 // audioNextPes rewritten CC = 1
    }

    "compute signed 33-bit timestamp differences correctly in signedPtsDiff" in {
      val _ = MpegTsSync.signedPtsDiff(100L, 50L) shouldBe 50L
      val _ = MpegTsSync.signedPtsDiff(50L, 100L) shouldBe -50L
      val _ = MpegTsSync.signedPtsDiff(10L, 0x1FFFFFFF0L) shouldBe 26L
      val _ = MpegTsSync.signedPtsDiff(0x1FFFFFFF0L, 10L) shouldBe -26L
      MpegTsSync.signedPtsDiff(90000L, 90000L) shouldBe 0L
    }

    "cacheFlow should recover video immediately on valid MPEG-2 slice code after TEI, stuffing prefix into adaptation field" in {
      val videoPid = 0x0101
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(
          videoPid = Some(videoPid)
        , videoStreamType = Some(0x02)
        )
      )

      val cleanVideo1 = buildKeyframePacket(videoPid, isH264 = false, isGop = false)
      val teiVideo = {
        val arr = buildMediaPacket(videoPid).toArray
        arr(1) = (arr(1) | 0x80).toByte // TEI = 1
        ByteString(arr)
      }
      // PUSI = 0 packet with mid-payload slice start code (00 00 01 05) at byte offset 10 (prefix bytes 4..9 orphaned)
      val midPayloadSliceVideo = {
        val arr = Array.fill[Byte](188)(0xAA.toByte)
        arr(0) = 0x47.toByte
        arr(1) = ((videoPid >> 8) & 0x1F).toByte // PUSI = 0
        arr(2) = (videoPid & 0xFF).toByte
        arr(3) = 0x10.toByte // payload only
        // Orphaned bytes at 4..9
        arr(10) = 0x00.toByte
        arr(11) = 0x00.toByte
        arr(12) = 0x01.toByte
        arr(13) = 0x05.toByte // slice code row 5 <= maxSliceRow (68)
        arr(14) = 0x38.toByte
        arr(15) = 0x00.toByte
        ByteString(arr)
      }
      val nextVideo = buildMediaPacket(videoPid)

      val out = Source.single(cleanVideo1 ++ teiVideo ++ midPayloadSliceVideo ++ nextVideo)
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = out.length shouldBe (188 * 4)
      val _ = (out(3) & 0x0F) shouldBe 0 // cleanVideo1 CC = 0
      val _ = out.slice(188, 376) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val recoveredPkt = out.slice(376, 564)
      val _ = (((recoveredPkt(1) & 0x1F) << 8) | (recoveredPkt(2) & 0xFF)) shouldBe videoPid
      val _ = (recoveredPkt(3) & 0x0F) shouldBe 1 // continuous outbound CC = 1
      val _ = ((recoveredPkt(3) & 0x30) >> 4) shouldBe 3 // adaptation field + payload (stuffed prefix)
      val _ = recoveredPkt.slice(10, 14) shouldBe ByteString(0x00, 0x00, 0x01, 0x05) // slice start code preserved
      val _ = (((out(564 + 1) & 0x1F) << 8) | (out(564 + 2) & 0xFF)) shouldBe videoPid
      (out(564 + 3) & 0x0F) shouldBe 2 // nextVideo continuous outbound CC = 2
    }

    "cacheFlow should recover video on MPEG-2 user_data (0xB2) after TEI without stuffing over closed captions" in {
      val videoPid = 0x0101
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(
          videoPid = Some(videoPid)
        , videoStreamType = Some(0x02)
        )
      )

      val cleanVideo1 = buildKeyframePacket(videoPid, isH264 = false, isGop = false)
      val teiVideo = {
        val arr = buildMediaPacket(videoPid).toArray
        arr(1) = (arr(1) | 0x80).toByte // TEI = 1
        ByteString(arr)
      }
      val midPayloadUserDataVideo = {
        val arr = Array.fill[Byte](188)(0xAA.toByte)
        arr(0) = 0x47.toByte
        arr(1) = ((videoPid >> 8) & 0x1F).toByte // PUSI = 0
        arr(2) = (videoPid & 0xFF).toByte
        arr(3) = 0x10.toByte // payload only
        // Orphaned bytes at 4..9; ATSC A/53 user_data at 10..18; valid slice at 24..29
        arr(10) = 0x00.toByte
        arr(11) = 0x00.toByte
        arr(12) = 0x01.toByte
        arr(13) = 0xB2.toByte
        arr(14) = 0x47.toByte
        arr(15) = 0x41.toByte
        arr(16) = 0x39.toByte
        arr(17) = 0x34.toByte
        arr(18) = 0x03.toByte
        arr(24) = 0x00.toByte
        arr(25) = 0x00.toByte
        arr(26) = 0x01.toByte
        arr(27) = 0x01.toByte
        arr(28) = 0x38.toByte
        arr(29) = 0x00.toByte
        ByteString(arr)
      }
      val nextVideo = buildMediaPacket(videoPid)

      val out = Source.single(cleanVideo1 ++ teiVideo ++ midPayloadUserDataVideo ++ nextVideo)
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = out.length shouldBe (188 * 4)
      val _ = (out(3) & 0x0F) shouldBe 0
      val _ = out.slice(188, 376) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val recoveredPkt = out.slice(376, 564)
      val _ = (((recoveredPkt(1) & 0x1F) << 8) | (recoveredPkt(2) & 0xFF)) shouldBe videoPid
      val _ = (recoveredPkt(3) & 0x0F) shouldBe 1
      val _ = ((recoveredPkt(3) & 0x30) >> 4) shouldBe 3
      val _ = (recoveredPkt(4) & 0xFF) shouldBe 5
      val _ = recoveredPkt(5) shouldBe 0x00.toByte
      val _ = recoveredPkt.slice(6, 10).forall(_ == 0xFF.toByte) shouldBe true
      val _ = recoveredPkt.slice(10, 19) shouldBe ByteString(0x00, 0x00, 0x01, 0xB2, 0x47, 0x41, 0x39, 0x34, 0x03)
      val _ = recoveredPkt.slice(24, 28) shouldBe ByteString(0x00, 0x00, 0x01, 0x01)
      val _ = (((out(564 + 1) & 0x1F) << 8) | (out(564 + 2) & 0xFF)) shouldBe videoPid
      (out(564 + 3) & 0x0F) shouldBe 2
    }

    "cacheFlow should recover video on H.264 SEI (nalType 6) after TEI without stuffing over closed captions" in {
      val videoPid = 0x0101
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(
          videoPid = Some(videoPid)
        , videoStreamType = Some(0x1B)
        )
      )

      val cleanVideo1 = buildKeyframePacket(videoPid, isH264 = true, isGop = false)
      val teiVideo = {
        val arr = buildMediaPacket(videoPid).toArray
        arr(1) = (arr(1) | 0x80).toByte // TEI = 1
        ByteString(arr)
      }
      val midPayloadSeiVideo = {
        val arr = Array.fill[Byte](188)(0xAA.toByte)
        arr(0) = 0x47.toByte
        arr(1) = ((videoPid >> 8) & 0x1F).toByte // PUSI = 0
        arr(2) = (videoPid & 0xFF).toByte
        arr(3) = 0x10.toByte // payload only
        // Orphaned bytes at 4..9; H.264 SEI (0x06) at 10..21; non-IDR slice (0x41) at 24..27
        arr(10) = 0x00.toByte
        arr(11) = 0x00.toByte
        arr(12) = 0x01.toByte
        arr(13) = 0x06.toByte
        arr(14) = 0x04.toByte
        arr(15) = 0xB5.toByte
        arr(16) = 0x00.toByte
        arr(17) = 0x31.toByte
        arr(18) = 0x47.toByte
        arr(19) = 0x41.toByte
        arr(20) = 0x39.toByte
        arr(21) = 0x34.toByte
        arr(24) = 0x00.toByte
        arr(25) = 0x00.toByte
        arr(26) = 0x01.toByte
        arr(27) = 0x41.toByte
        ByteString(arr)
      }
      val nextVideo = buildMediaPacket(videoPid)

      val out = Source.single(cleanVideo1 ++ teiVideo ++ midPayloadSeiVideo ++ nextVideo)
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = out.length shouldBe (188 * 4)
      val _ = (out(3) & 0x0F) shouldBe 0
      val _ = out.slice(188, 376) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val recoveredPkt = out.slice(376, 564)
      val _ = (((recoveredPkt(1) & 0x1F) << 8) | (recoveredPkt(2) & 0xFF)) shouldBe videoPid
      val _ = (recoveredPkt(3) & 0x0F) shouldBe 1
      val _ = ((recoveredPkt(3) & 0x30) >> 4) shouldBe 3
      val _ = (recoveredPkt(4) & 0xFF) shouldBe 5
      val _ = recoveredPkt(5) shouldBe 0x00.toByte
      val _ = recoveredPkt.slice(6, 10).forall(_ == 0xFF.toByte) shouldBe true
      val _ = recoveredPkt.slice(10, 22) shouldBe ByteString(0x00, 0x00, 0x01, 0x06, 0x04, 0xB5, 0x00, 0x31, 0x47, 0x41, 0x39, 0x34)
      val _ = recoveredPkt.slice(24, 28) shouldBe ByteString(0x00, 0x00, 0x01, 0x41)
      val _ = (((out(564 + 1) & 0x1F) << 8) | (out(564 + 2) & 0xFF)) shouldBe videoPid
      (out(564 + 3) & 0x0F) shouldBe 2
    }

    "cacheFlow should preserve PCR in PCR-only adaptation-field packet on video CC error" in {
      val videoPid = 0x0101
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(
          videoPid = Some(videoPid)
        , pcrPid = Some(videoPid)
        , videoStreamType = Some(0x02)
        )
      )

      val cleanVideo1 = buildKeyframePacket(videoPid, isH264 = false, isGop = false)
      // Packet with CC jump (1 -> 5), TEI = 0, but valid adaptation-field PCR
      val ccErrorWithPcr = buildVideoPacketWithPcr(videoPid, pcr = 543210L, cc = 5, tei = false)
      // Mid-PES continuation packet without slice or PES header (dropped as null packet)
      val trailingMidPes = buildMediaPacket(videoPid)
      // PES header recovery packet
      val recoveryPes = buildVideoPesPacket(videoPid, pts = 93003L, pusi = true, cc = 7, isKeyframe = false)

      val out = Source.single(cleanVideo1 ++ ccErrorWithPcr ++ trailingMidPes ++ recoveryPes)
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = out.length shouldBe (188 * 4)
      val _ = (out(3) & 0x0F) shouldBe 0 // cleanVideo1 CC = 0
      val pcrPkt = out.slice(188, 376)
      val _ = (((pcrPkt(1) & 0x1F) << 8) | (pcrPkt(2) & 0xFF)) shouldBe videoPid
      val _ = ((pcrPkt(3) & 0x30) >> 4) shouldBe 2 // adaptation field only
      val _ = (pcrPkt(3) & 0x0F) shouldBe 0 // adaptation-only packet preserves previous CC = 0
      val _ = (pcrPkt(4) & 0xFF) shouldBe 183 // full 183-byte adaptation field
      val _ = (pcrPkt(5) & 0x10) should not be 0 // PCR flag set
      val _ = FreezeFramePacer.readPcrBase(pcrPkt.toArray, 0) shouldBe Some(543210L)
      val _ = out.slice(376, 564) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = (((out(564 + 1) & 0x1F) << 8) | (out(564 + 2) & 0xFF)) shouldBe videoPid
      (out(564 + 3) & 0x0F) shouldBe 1 // recoveryPes continuous payload CC = 1
    }

    "cacheFlow should neutralize out-of-bounds MPEG-2 slice codes and restore mutated sequence headers once locked" in {
      val videoPid = 0x0101
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacket(pmtPid = 0x0100, pcrPid = 0x0101, videoPid = videoPid)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())

      // 12-byte Sequence Header for 1920x1080 (maxSliceRow = 68)
      val lockedSeqHeaderBytes = Array[Byte](
        0x00.toByte, 0x00.toByte, 0x01.toByte, 0xB3.toByte,
        0x78.toByte, 0x04.toByte, 0x38.toByte, 0x12.toByte,
        0x34.toByte, 0x56.toByte, 0x78.toByte, 0x9A.toByte
      )

      def makeSeqPacket(seqBytes: Array[Byte]): ByteString = {
        val arr = Array.fill[Byte](188)(0xFF.toByte)
        arr(0) = 0x47.toByte
        arr(1) = (0x40 | ((videoPid >> 8) & 0x1F)).toByte
        arr(2) = (videoPid & 0xFF).toByte
        arr(3) = 0x10.toByte
        val pesHdr = Array[Byte](0x00.toByte, 0x00.toByte, 0x01.toByte, 0xE0.toByte, 0x00.toByte, 0x00.toByte, 0x80.toByte, 0x00.toByte, 0x00.toByte)
        System.arraycopy(pesHdr, 0, arr, 4, pesHdr.length)
        System.arraycopy(seqBytes, 0, arr, 4 + pesHdr.length, 12)
        ByteString(arr)
      }

      val seqPkt1 = makeSeqPacket(lockedSeqHeaderBytes)
      val seqPkt2 = makeSeqPacket(lockedSeqHeaderBytes)

      // Packet with out-of-bounds slice code 0x99 (row 153 > 68) and valid slice code 0x02
      val poisonSlicePkt = {
        val arr = Array.fill[Byte](188)(0xAA.toByte)
        arr(0) = 0x47.toByte
        arr(1) = ((videoPid >> 8) & 0x1F).toByte
        arr(2) = (videoPid & 0xFF).toByte
        arr(3) = 0x10.toByte
        arr(4) = 0x00.toByte
        arr(5) = 0x00.toByte
        arr(6) = 0x01.toByte
        arr(7) = 0x99.toByte // out-of-bounds slice code
        arr(8) = 0x00.toByte
        arr(9) = 0x00.toByte
        arr(10) = 0x01.toByte
        arr(11) = 0x02.toByte // valid slice code
        ByteString(arr)
      }

      // Packet with mutated sequence header (byte 8 tampered to 0xFF)
      val mutatedSeqHeaderBytes = lockedSeqHeaderBytes.clone()
      mutatedSeqHeaderBytes(8) = 0xFF.toByte
      val mutatedSeqPkt = makeSeqPacket(mutatedSeqHeaderBytes)

      val out = Source(List(pat, pmt, seqPkt1, seqPkt2, poisonSlicePkt, mutatedSeqPkt))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.seq)
        .futureValue

      val _ = out.length shouldBe 6
      // Packet index 4 is poisonSlicePkt: dropped and replaced with null packet
      val _ = out(4) shouldBe MpegTsSync.MPEGTS_NULL_PACKET

      // Packet index 5 is mutatedSeqPkt: should have been restored to lockedSeqHeaderBytes
      val restoredSeq = out(5)
      restoredSeq.slice(13, 25) shouldBe ByteString.fromArray(lockedSeqHeaderBytes)
    }

    "cacheFlow should lock 22-byte 0xB3+0xB5 header across intra quantiser matrix and restore corrupted 0xB3 and 0xB5 1x while preserving 0xB5 8x" in {
      val videoPid = 0x0101
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacket(pmtPid = 0x0100, pcrPid = 0x0101, videoPid = videoPid)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())

      val seqHdr12 = Array[Byte](
        0x00.toByte, 0x00.toByte, 0x01.toByte, 0xB3.toByte,
        0x78.toByte, 0x04.toByte, 0x38.toByte, 0x34.toByte,
        0x12.toByte, 0x34.toByte, 0x56.toByte, 0x82.toByte // load_intra_quantiser_matrix = 1
      )
      val intraMatrix = Array.fill[Byte](64)(0x10.toByte)
      val seqExt10 = Array[Byte](
        0x00.toByte, 0x00.toByte, 0x01.toByte, 0xB5.toByte,
        0x14.toByte, 0x82.toByte, 0x00.toByte, 0x01.toByte,
        0x00.toByte, 0x00.toByte
      )
      val picCodingExt = Array[Byte](
        0x00.toByte, 0x00.toByte, 0x01.toByte, 0xB5.toByte,
        0x8F.toByte, 0xFF.toByte, 0xF3.toByte, 0x41.toByte,
        0x80.toByte
      )

      def makeKeyframePacket(hdr: Array[Byte], ext: Array[Byte], cc: Int): ByteString = {
        val arr = Array.fill[Byte](188)(0xFF.toByte)
        arr(0) = 0x47.toByte
        arr(1) = (0x40 | ((videoPid >> 8) & 0x1F)).toByte
        arr(2) = (videoPid & 0xFF).toByte
        arr(3) = (0x10 | (cc & 0x0F)).toByte
        val pesHdr = Array[Byte](0x00.toByte, 0x00.toByte, 0x01.toByte, 0xE0.toByte, 0x00.toByte, 0x00.toByte, 0x80.toByte, 0x00.toByte, 0x00.toByte)
        System.arraycopy(pesHdr, 0, arr, 4, pesHdr.length)
        val esStart = 4 + pesHdr.length // 13
        System.arraycopy(hdr, 0, arr, esStart, 12)
        System.arraycopy(intraMatrix, 0, arr, esStart + 12, 64)
        System.arraycopy(ext, 0, arr, esStart + 76, 10)
        System.arraycopy(picCodingExt, 0, arr, esStart + 86, picCodingExt.length)
        ByteString(arr)
      }

      val kf1 = makeKeyframePacket(seqHdr12, seqExt10, cc = 0)
      val kf2 = makeKeyframePacket(seqHdr12, seqExt10, cc = 1)

      val badHdr = seqHdr12.clone()
      badHdr(5) = 0x00.toByte
      badHdr(6) = 0x00.toByte
      val badExt = seqExt10.clone()
      badExt(5) = 0x8C.toByte // progressive_sequence=1, chroma_format=4:2:2
      badExt(6) = 0x20.toByte // vertical_size_extension=1
      val corruptedKf = makeKeyframePacket(badHdr, badExt, cc = 2)

      val out = Source(List(pat, pmt, kf1, kf2, corruptedKf))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.seq)
        .futureValue

      val _ = out.length shouldBe 5
      val locked = cachedHeadersRef.get().lockedSeqHeader
      val _ = locked.isDefined shouldBe true
      val _ = locked.get.length shouldBe 22
      val _ = (locked.get(11) & 0x03) shouldBe 0
      val _ = locked.get.slice(12, 22) shouldBe ByteString.fromArray(seqExt10)

      val sanitized = out(4)
      val _ = sanitized.slice(13, 25) shouldBe ByteString.fromArray(seqHdr12)
      val _ = sanitized.slice(89, 99) shouldBe ByteString.fromArray(seqExt10)
      sanitized.slice(99, 99 + picCodingExt.length) shouldBe ByteString.fromArray(picCodingExt)
    }

    "cacheFlow should not lock unconfirmed 0xB5 on mismatch and should upgrade 12-byte lock once two clean 0xB5 extensions match" in {
      val videoPid = 0x0101
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacket(pmtPid = 0x0100, pcrPid = 0x0101, videoPid = videoPid)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())

      val seqHdr12 = Array[Byte](
        0x00.toByte, 0x00.toByte, 0x01.toByte, 0xB3.toByte,
        0x78.toByte, 0x04.toByte, 0x38.toByte, 0x34.toByte,
        0x12.toByte, 0x34.toByte, 0x56.toByte, 0x80.toByte
      )
      val cleanExt = Array[Byte](
        0x00.toByte, 0x00.toByte, 0x01.toByte, 0xB5.toByte,
        0x14.toByte, 0x82.toByte, 0x00.toByte, 0x01.toByte,
        0x00.toByte, 0x00.toByte
      )
      val flippedProgExt = cleanExt.clone()
      flippedProgExt(5) = 0x8A.toByte // progressive_sequence = 1 (passes structural validity, disagrees with cleanExt)

      def makePkt(ext: Array[Byte], cc: Int): ByteString = {
        val arr = Array.fill[Byte](188)(0xFF.toByte)
        arr(0) = 0x47.toByte
        arr(1) = (0x40 | ((videoPid >> 8) & 0x1F)).toByte
        arr(2) = (videoPid & 0xFF).toByte
        arr(3) = (0x10 | (cc & 0x0F)).toByte
        val pesHdr = Array[Byte](0x00.toByte, 0x00.toByte, 0x01.toByte, 0xE0.toByte, 0x00.toByte, 0x00.toByte, 0x80.toByte, 0x00.toByte, 0x00.toByte)
        System.arraycopy(pesHdr, 0, arr, 4, pesHdr.length)
        System.arraycopy(seqHdr12, 0, arr, 13, 12)
        System.arraycopy(ext, 0, arr, 25, 10)
        ByteString(arr)
      }

      // First run only kf1 (clean) + kf2 (flipped progressive_sequence): must lock 12B only, NOT the flipped 0xB5
      val refMismatch = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val _ = Source(List(pat, pmt, makePkt(cleanExt, 0), makePkt(flippedProgExt, 1)))
        .via(MpegTsSync.cacheFlow(refMismatch))
        .runWith(Sink.seq)
        .futureValue
      val _ = refMismatch.get().lockedSeqHeader.map(_.length) shouldBe Some(12)

      // Next run kf1 (clean), kf2 (flipped), kf3 (clean), kf4 (clean), kf5 (corrupted):
      // kf3+kf4 upgrade lock to clean 22B, and kf5 is restored to cleanExt.
      val out = Source(List(
        pat, pmt,
        makePkt(cleanExt, 0),
        makePkt(flippedProgExt, 1),
        makePkt(cleanExt, 2),
        makePkt(cleanExt, 3),
        makePkt(flippedProgExt, 4)
      ))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.seq)
        .futureValue

      val _ = cachedHeadersRef.get().lockedSeqHeader.map(_.length) shouldBe Some(22)
      val _ = cachedHeadersRef.get().lockedSeqHeader.get.slice(12, 22) shouldBe ByteString.fromArray(cleanExt)
      out(6).slice(25, 35) shouldBe ByteString.fromArray(cleanExt)
    }

    "cacheFlow should lock split-packet 0xB3 (PUSI=1) + 0xB5 1x (PUSI=0) and sanitize subsequent PUSI=0 0xB5 corruption" in {
      val videoPid = 0x0101
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacket(pmtPid = 0x0100, pcrPid = 0x0101, videoPid = videoPid)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())

      val seqHdr12 = Array[Byte](
        0x00.toByte, 0x00.toByte, 0x01.toByte, 0xB3.toByte,
        0x78.toByte, 0x04.toByte, 0x38.toByte, 0x34.toByte,
        0x12.toByte, 0x34.toByte, 0x56.toByte, 0x82.toByte
      )
      val seqExt10 = Array[Byte](
        0x00.toByte, 0x00.toByte, 0x01.toByte, 0xB5.toByte,
        0x14.toByte, 0x82.toByte, 0x00.toByte, 0x01.toByte,
        0x00.toByte, 0x00.toByte
      )

      def makeB3Pkt(cc: Int): ByteString = {
        val arr = Array.fill[Byte](188)(0x10.toByte)
        arr(0) = 0x47.toByte
        arr(1) = (0x40 | ((videoPid >> 8) & 0x1F)).toByte
        arr(2) = (videoPid & 0xFF).toByte
        arr(3) = (0x10 | (cc & 0x0F)).toByte
        val pesHdr = Array[Byte](0x00.toByte, 0x00.toByte, 0x01.toByte, 0xE0.toByte, 0x00.toByte, 0x00.toByte, 0x80.toByte, 0x00.toByte, 0x00.toByte)
        System.arraycopy(pesHdr, 0, arr, 4, pesHdr.length)
        System.arraycopy(seqHdr12, 0, arr, 13, 12)
        ByteString(arr)
      }

      def makeB5ContPkt(ext: Array[Byte], cc: Int): ByteString = {
        val arr = Array.fill[Byte](188)(0x10.toByte)
        arr(0) = 0x47.toByte
        arr(1) = ((videoPid >> 8) & 0x1F).toByte // PUSI = 0
        arr(2) = (videoPid & 0xFF).toByte
        arr(3) = (0x10 | (cc & 0x0F)).toByte
        System.arraycopy(ext, 0, arr, 10, 10)
        ByteString(arr)
      }

      val badExt = seqExt10.clone()
      badExt(5) = 0x8C.toByte
      badExt(6) = 0x20.toByte

      val out = Source(List(
        pat, pmt,
        makeB3Pkt(0), makeB5ContPkt(seqExt10, 1),
        makeB3Pkt(2), makeB5ContPkt(seqExt10, 3),
        makeB3Pkt(4), makeB5ContPkt(badExt, 5)
      ))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.seq)
        .futureValue

      val _ = cachedHeadersRef.get().lockedSeqHeader.map(_.length) shouldBe Some(22)
      val _ = cachedHeadersRef.get().lockedSeqHeader.get.slice(12, 22) shouldBe ByteString.fromArray(seqExt10)
      out(7).slice(10, 20) shouldBe ByteString.fromArray(seqExt10)
    }

    "cacheFlow should gate audio on TEI/CC error and reject PUSI=1 packet with garbage elementary bytes until valid syncword arrives" in {
      val audioPid = 0x0102
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(
          videoPid = Some(0x0101)
        , audioPids = Seq(audioPid)
        , audioStreamTypes = Map(audioPid -> 0x81)
        )
      )

      val audio1 = buildAudioPesPacket(audioPid, pts = 90000L, cc = 1, withValidSyncword = true)
      // TEI error
      val audioTei = {
        val arr = buildAudioPesPacket(audioPid, pts = 92880L, cc = 2, withValidSyncword = true).toArray
        arr(1) = (arr(1) | 0x80).toByte // TEI = 1
        ByteString(arr)
      }
      // PUSI = 1 packet, but with garbage elementary bytes (no 0x0B77 syncword)
      val audioGarbagePusi = buildAudioPesPacket(audioPid, pts = 95760L, cc = 3, withValidSyncword = false)
      // PUSI = 0 packet (continuation)
      val audioMidPes = withCc(buildMediaPacket(audioPid), cc = 4, pusi = false)
      // PUSI = 1 packet with valid AC-3 syncword
      val audioValidPusi = buildAudioPesPacket(audioPid, pts = 98640L, cc = 5, withValidSyncword = true)

      val out = Source.single(audio1 ++ audioTei ++ audioGarbagePusi ++ audioMidPes ++ audioValidPusi)
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = out.length shouldBe (188 * 5)
      val _ = (out(3) & 0x0F) shouldBe 0 // audio1 rewritten CC = 0
      val _ = out.slice(188, 376) shouldBe MpegTsSync.MPEGTS_NULL_PACKET // TEI packet
      val _ = out.slice(376, 564) shouldBe MpegTsSync.MPEGTS_NULL_PACKET // garbage PUSI packet remained gated!
      val _ = out.slice(564, 752) shouldBe MpegTsSync.MPEGTS_NULL_PACKET // mid-PES packet remained gated!
      val recoveredAudio = out.slice(752, 940)
      val _ = (((recoveredAudio(1) & 0x1F) << 8) | (recoveredAudio(2) & 0xFF)) shouldBe audioPid
      (recoveredAudio(3) & 0x0F) shouldBe 1 // audioValidPusi continuous CC = 1
    }

    "cacheFlow should drop single-packet PTS outliers jumping > 2s and their continuation slices even when freezeThreshold is Duration.Zero" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(
          videoPid = Some(videoPid)
        , videoStreamType = Some(0x02)
        , audioPids = Seq(audioPid)
        , audioStreamTypes = Map(audioPid -> 0x81)
        )
      )
      val latestMetricsRef = new AtomicReference[StreamMetrics.WindowSnapshot](StreamMetrics.WindowSnapshot.initial)

      val v1 = buildVideoPesPacket(videoPid, pts = 90000L, cc = 1)
      val a1 = buildAudioPesPacket(audioPid, pts = 90000L, cc = 1)
      val v2 = buildVideoPesPacket(videoPid, pts = 93003L, cc = 2)
      // Outlier jump of +406,997 ticks (> 180,000 ticks = 2s)
      val vOutlier = buildVideoPesPacket(videoPid, pts = 500000L, cc = 3)
      val v4 = buildVideoPesPacket(videoPid, pts = 96006L, cc = 4)

      val out = Source.single(v1 ++ a1 ++ v2 ++ vOutlier ++ v4)
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = Duration.Zero
          , latestMetricsRef = Some(latestMetricsRef)
          )
        )
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = out.length shouldBe (188 * 5)
      val p1Pts = FreezeFramePacer.readPtsDts(out.slice(0, 188).toArray, 4, 188).map(_._1)
      val a1Pts = FreezeFramePacer.readPtsDts(out.slice(188, 376).toArray, 4, 188).map(_._1)
      val p2Pts = FreezeFramePacer.readPtsDts(out.slice(376, 564).toArray, 4, 188).map(_._1)
      val p3Pkt = out.slice(564, 752)
      val p4Pkt = out.slice(752, 940)
      val p4Pts = FreezeFramePacer.readPtsDts(p4Pkt.toArray, 4, 188).map(_._1)

      val _ = p1Pts shouldBe Some(90000L)
      val _ = a1Pts shouldBe Some(90000L)
      val _ = p2Pts shouldBe Some(93003L)
      // Corrupt outlier PES packet is dropped as MPEGTS_NULL_PACKET rather than emitted downstream
      val _ = p3Pkt shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = p4Pts shouldBe Some(96006L)
      // Outbound CC on v4 continues seamlessly from v2 (0 -> 1 -> 2)
      val _ = (p4Pkt(3) & 0x0F) shouldBe 2

      val snap = latestMetricsRef.get()
      val _ = snap.ptsScrubs shouldBe 1L
      val _ = snap.videoFramesTotal shouldBe 4L
      val _ = snap.videoFramesClean shouldBe 3L
      snap.avSkewMs shouldBe ((6006L * 1000L) / 90000L)
    }

    "cacheFlow should rebase timestamps across confirmed PTS reset and preserve PTS-DTS decode offsets" in {
      val videoPid = 0x0101
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(videoPid = Some(videoPid), videoStreamType = Some(0x02))
      )

      val v1 = buildVideoPesPacket(videoPid, pts = 900000L, dtsOpt = Some(891000L), cc = 1)
      val v2 = buildVideoPesPacket(videoPid, pts = 903003L, dtsOpt = Some(894003L), cc = 2)
      // Upstream encoder PTS/DTS resets back near 0 across consecutive packets
      val vReset1 = buildVideoPesPacket(videoPid, pts = 9009L, dtsOpt = Some(0L), cc = 3)
      val vReset2 = buildVideoPesPacket(videoPid, pts = 12012L, dtsOpt = Some(3003L), cc = 4)
      val vReset3 = buildVideoPesPacket(videoPid, pts = 15015L, dtsOpt = Some(6006L), cc = 5)

      val out = Source.single(v1 ++ v2 ++ vReset1 ++ vReset2 ++ vReset3)
        .via(MpegTsSync.cacheFlow(cachedHeadersRef, freezeThreshold = 10.seconds))
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = out.length shouldBe (188 * 5)
      val (p1Pts, p1Dts) = FreezeFramePacer.readPtsDts(out.slice(0, 188).toArray, 4, 188).get
      val (p2Pts, p2Dts) = FreezeFramePacer.readPtsDts(out.slice(188, 376).toArray, 4, 188).get
      val p3Pkt = out.slice(376, 564)
      val p4Pkt = out.slice(564, 752)
      val p5Pkt = out.slice(752, 940)
      val (p4Pts, p4Dts) = FreezeFramePacer.readPtsDts(p4Pkt.toArray, 4, 188).get
      val (p5Pts, p5Dts) = FreezeFramePacer.readPtsDts(p5Pkt.toArray, 4, 188).get

      val _ = p1Pts shouldBe 900000L
      val _ = p1Dts shouldBe Some(891000L)
      val _ = p2Pts shouldBe 903003L
      val _ = p2Dts shouldBe Some(894003L)
      // First unconfirmed reset packet is dropped while recording pendingOutlierPts
      val _ = p3Pkt shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      // Second packet confirms the new timeline, rebases monotonically, and preserves the exact 9009-tick PTS-DTS offset
      val _ = p4Pts shouldBe 906006L
      val _ = p4Dts shouldBe Some(896997L)
      val _ = (p4Pkt(3) & 0x0F) shouldBe 2
      val _ = p5Pts shouldBe 909009L
      val _ = p5Dts shouldBe Some(900000L)
      (p5Pkt(3) & 0x0F) shouldBe 3
    }

    "cacheFlow should preserve native B-frame decode-order PTS/DTS and audio/PCR timestamps without rebasing or scrambling" in {
      val videoPid = 0x0101
      val audioPid = 0x0102

      val pcrPkt = ByteString.fromArray(FreezeFramePacer.pcrOnlyPacket(videoPid, cc = 0, pcrBase = 80000L))
      val vI = buildVideoPesPacket(videoPid, pts = 90090L, dtsOpt = Some(81081L), cc = 1, isKeyframe = true)
      val a1 = buildAudioPesPacket(audioPid, pts = 83000L, cc = 1, withValidSyncword = true)
      val vB1 = buildVideoPesPacket(videoPid, pts = 84084L, dtsOpt = Some(84084L), cc = 2)
      val vB2 = buildVideoPesPacket(videoPid, pts = 87087L, dtsOpt = Some(87087L), cc = 3)
      val a2 = buildAudioPesPacket(audioPid, pts = 86000L, cc = 2, withValidSyncword = true)
      val vP = buildVideoPesPacket(videoPid, pts = 99099L, dtsOpt = Some(90090L), cc = 4)
      val vB3 = buildVideoPesPacket(videoPid, pts = 93093L, dtsOpt = Some(93093L), cc = 5)
      val vB4 = buildVideoPesPacket(videoPid, pts = 96096L, dtsOpt = Some(96096L), cc = 6)
      val a3 = buildAudioPesPacket(audioPid, pts = 89000L, cc = 3, withValidSyncword = true)

      val inputGop = pcrPkt ++ vI ++ a1 ++ vB1 ++ vB2 ++ a2 ++ vP ++ vB3 ++ vB4 ++ a3

      def verifyStream(flow: Flow[ByteString, ByteString, NotUsed]): org.scalatest.Assertion = {
        val out = Source.single(inputGop)
          .via(flow)
          .runWith(Sink.fold(ByteString.empty)(_ ++ _))
          .futureValue

        val _ = out.length shouldBe (188 * 10)

        // Packet 0: PCR packet
        val pcrPktOut = out.slice(0, 188).toArray
        val _ = FreezeFramePacer.readPcrBase(pcrPktOut, 0) shouldBe Some(80000L)

        // Packet 1: I-frame (PTS = 90090L, DTS = 81081L)
        val vIOut = out.slice(188, 376).toArray
        val _ = FreezeFramePacer.readPtsDts(vIOut, 4, 188) shouldBe Some((90090L, Some(81081L)))

        // Packet 2: Audio 1 (PTS = 83000L)
        val a1Out = out.slice(376, 564).toArray
        val _ = FreezeFramePacer.readPtsDts(a1Out, 4, 188).map(_._1) shouldBe Some(83000L)

        // Packet 3: B-frame 1 (PTS = 84084L, DTS = 84084L)
        val vB1Out = out.slice(564, 752).toArray
        val _ = FreezeFramePacer.readPtsDts(vB1Out, 4, 188) shouldBe Some((84084L, Some(84084L)))

        // Packet 4: B-frame 2 (PTS = 87087L, DTS = 87087L)
        val vB2Out = out.slice(752, 940).toArray
        val _ = FreezeFramePacer.readPtsDts(vB2Out, 4, 188) shouldBe Some((87087L, Some(87087L)))

        // Packet 5: Audio 2 (PTS = 86000L)
        val a2Out = out.slice(940, 1128).toArray
        val _ = FreezeFramePacer.readPtsDts(a2Out, 4, 188).map(_._1) shouldBe Some(86000L)

        // Packet 6: P-frame (PTS = 99099L, DTS = 90090L)
        val vPOut = out.slice(1128, 1316).toArray
        val _ = FreezeFramePacer.readPtsDts(vPOut, 4, 188) shouldBe Some((99099L, Some(90090L)))

        // Packet 7: B-frame 3 (PTS = 93093L, DTS = 93093L)
        val vB3Out = out.slice(1316, 1504).toArray
        val _ = FreezeFramePacer.readPtsDts(vB3Out, 4, 188) shouldBe Some((93093L, Some(93093L)))

        // Packet 8: B-frame 4 (PTS = 96096L, DTS = 96096L)
        val vB4Out = out.slice(1504, 1692).toArray
        val _ = FreezeFramePacer.readPtsDts(vB4Out, 4, 188) shouldBe Some((96096L, Some(96096L)))

        // Packet 9: Audio 3 (PTS = 89000L)
        val a3Out = out.slice(1692, 1880).toArray
        FreezeFramePacer.readPtsDts(a3Out, 4, 188).map(_._1) shouldBe Some(89000L)
      }

      def newHeadersRef(): AtomicReference[MpegTsSync.CachedHeaders] =
        new AtomicReference[MpegTsSync.CachedHeaders](
          MpegTsSync.CachedHeaders(
            videoPid = Some(videoPid)
          , videoStreamType = Some(0x02)
          , audioPids = Seq(audioPid)
          , audioStreamTypes = Map(audioPid -> 0x81)
          )
        )

      // Test with disabled freezeThreshold (Duration.Zero)
      val _ = verifyStream(MpegTsSync.cacheFlow(newHeadersRef(), freezeThreshold = Duration.Zero))

      // Test with default freezeThreshold (10.seconds, active timestamp normalization)
      val _ = MpegTsSync.DefaultFreezeThreshold shouldBe 10.seconds
      verifyStream(MpegTsSync.cacheFlow(newHeadersRef()))
    }

    "cacheFlow should synthesize freeze-frame video and audio during upstream stalls and resume on live keyframe" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(
        pmtPid = 0x0100
      , pcrPid = videoPid
      , videoPid = videoPid
      , videoStreamType = 0x02
      , audioPid = audioPid
      , audioStreamType = 0x81
      )
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())

      val initialKeyframe = buildVideoPesPacket(videoPid, pts = 90000L, cc = 1, isKeyframe = true)
      val initialAudio = buildAudioPesPacket(audioPid, pts = 90000L, cc = 1, withValidSyncword = true)

      val (queue, probe) = Source.queue[ByteString](bufferSize = 64)
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = 80.millis
          , freezeTickInterval = 30.millis
          )
        )
        .toMat(Sink.seq)(org.apache.pekko.stream.scaladsl.Keep.both)
        .run()

      val _ = queue.offer(pat ++ pmt ++ initialKeyframe ++ initialAudio)

      // Stall upstream for 160ms (exceeding freezeThreshold of 80ms)
      Thread.sleep(160L)

      // Live non-keyframe video packet (should be gated while awaiting first live keyframe after stall)
      val liveNonKeyframe = buildVideoPesPacket(videoPid, pts = 120000L, cc = 2, isKeyframe = false, sliceRow = Some(1))
      // Live keyframe packet (resumes stream)
      val liveKeyframe = buildVideoPesPacket(videoPid, pts = 123003L, cc = 3, isKeyframe = true)

      val _ = queue.offer(liveNonKeyframe ++ liveKeyframe)
      queue.complete()

      val emitted = probe.futureValue.foldLeft(ByteString.empty)(_ ++ _)
      val packetCount = emitted.length / 188
      val _ = packetCount should be > 6 // Initial packets + at least one synthetic freeze frame + live packets

      // Verify that emitted packets on videoPid and audioPid maintain strictly continuous CC
      var lastVideoCc = -1
      var lastAudioCc = -1
      var syntheticVideoFound = false
      var i = 0
      while (i < packetCount) {
        val pkt = emitted.slice(i * 188, (i + 1) * 188)
        val pid = (((pkt(1) & 0x1F) << 8) | (pkt(2) & 0xFF))
        val cc = pkt(3) & 0x0F
        if (pid == videoPid) {
          if (lastVideoCc >= 0) {
            val _ = cc shouldBe ((lastVideoCc + 1) & 0x0F)
          }
          lastVideoCc = cc
          if (i > 3 && i < packetCount - 2) {
            syntheticVideoFound = true
          }
        } else if (pid == audioPid) {
          if (lastAudioCc >= 0) {
            val _ = cc shouldBe ((lastAudioCc + 1) & 0x0F)
          }
          lastAudioCc = cc
        }
        i += 1
      }
      syntheticVideoFound shouldBe true
    }

    "cacheFlow should pace ADTS AAC silent freeze audio at exact 1920-tick codec rate and skip overlapping live audio splice" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(
        pmtPid = 0x0100
      , pcrPid = videoPid
      , videoPid = videoPid
      , videoStreamType = 0x02
      , audioPid = audioPid
      , audioStreamType = 0x0F
      )
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())

      val initialKeyframe = buildVideoPesPacket(videoPid, pts = 90000L, cc = 1, isKeyframe = true)
      val initialAudio = buildAdtsAudioPesPacket(audioPid, pts = 90000L, cc = 1)

      val (queue, probe) = Source.queue[ByteString](bufferSize = 64)
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = 60.millis
          , freezeTickInterval = 25.millis
          )
        )
        .toMat(Sink.seq)(org.apache.pekko.stream.scaladsl.Keep.both)
        .run()

      val _ = queue.offer(pat ++ pmt ++ initialKeyframe ++ initialAudio)

      // Stall long enough for multiple freeze bursts (12+ video frames, ~18+ ADTS audio frames)
      Thread.sleep(240L)

      // Resume with live keyframe + an overlapping leading audio packet (behind last synthetic audio) + clean forward audio
      val liveKeyframe = buildVideoPesPacket(videoPid, pts = 500000L, cc = 2, isKeyframe = true)
      val overlappingAudio = buildAdtsAudioPesPacket(audioPid, pts = 494000L, cc = 2)
      val forwardAudio = buildAdtsAudioPesPacket(audioPid, pts = 505000L, cc = 3)
      val _ = queue.offer(liveKeyframe ++ overlappingAudio ++ forwardAudio)
      queue.complete()

      val emitted = probe.futureValue.foldLeft(ByteString.empty)(_ ++ _)
      val pktCount = emitted.length / 188
      val videoPtsList = scala.collection.mutable.ArrayBuffer.empty[Long]
      val audioPtsList = scala.collection.mutable.ArrayBuffer.empty[Long]
      var lastAudioCc = -1
      var i = 0
      while (i < pktCount) {
        val pkt = emitted.slice(i * 188, (i + 1) * 188).toArray
        val pid = ((pkt(1) & 0x1F) << 8) | (pkt(2) & 0xFF)
        val pusi = (pkt(1) & 0x40) != 0
        val cc = pkt(3) & 0x0F
        if (pid == audioPid) {
          if (lastAudioCc >= 0) {
            val _ = cc shouldBe ((lastAudioCc + 1) & 0x0F)
          }
          lastAudioCc = cc
        }
        if (pusi) {
          val pesOff = FreezeFramePacer.findPesHeaderOffset(pkt, 0)
          if (pesOff >= 0) {
            val pts = FreezeFramePacer.readPesPts(pkt, pesOff, 188)
            if (pts >= 0L) {
              if (pid == videoPid) videoPtsList += pts
              else if (pid == audioPid) audioPtsList += pts
            }
          }
        }
        i += 1
      }

      // Multiple synthetic freeze frames emitted, with ~1.56x more ADTS audio frames than video frames
      val _ = videoPtsList.size should be >= 7
      val _ = audioPtsList.size should be > videoPtsList.size

      // Every emitted audio PTS must be strictly monotonic (overlapping leading live audio dropped cleanly)
      var j = 1
      while (j < audioPtsList.size) {
        val _ = audioPtsList(j) should be > audioPtsList(j - 1)
        j += 1
      }

      // Freeze audio frames (indices 1 .. audioPtsList.size - 2) must step by exact 1920 ticks (48 kHz ADTS)
      var k = 2
      while (k < audioPtsList.size - 1) {
        val _ = (audioPtsList(k) - audioPtsList(k - 1)) shouldBe FreezeFramePacer.AdtsStepTicks
        k += 1
      }

      // Last synthetic audio frame before live resume must track last synthetic video frame within <= 1 ADTS frame (1920 ticks)
      val lastFreezeVideoPts = videoPtsList(videoPtsList.size - 2)
      val lastFreezeAudioPts = audioPtsList(audioPtsList.size - 2)
      val driftTicks = lastFreezeVideoPts - lastFreezeAudioPts
      val _ = driftTicks should be >= 0L
      val _ = driftTicks should be < FreezeFramePacer.AdtsStepTicks
      // Overlapping leading live audio (494000) was skipped, and forward live audio (505000 = liveKey + 5000) resumed cleanly
      audioPtsList.last shouldBe (videoPtsList.last + 5000L)
    }

    "alignToIFrame should align and emit PUSI=1 audio packets immediately while waiting for video keyframe (Failure Mode G fix)" in {
      val videoPid = 0x0101
      val audioPid = 0x0102

      val midGopVideo1 = buildMediaPacket(videoPid, cc = 1)
      val midPesAudio = buildMediaPacket(audioPid, cc = 1)
      val pusiAudio1 = buildAudioPesPacket(audioPid, pts = 90000L, cc = 2, withValidSyncword = true)
      val contAudio1 = buildMediaPacket(audioPid, cc = 3)
      val midGopVideo2 = buildMediaPacket(videoPid, cc = 2)
      val videoKeyframe = buildKeyframePacket(videoPid, isH264 = false, isGop = false)

      val emitted = Source(List(midGopVideo1, midPesAudio, pusiAudio1, contAudio1, midGopVideo2, videoKeyframe))
        .via(
          MpegTsSync.alignToIFrame(
            videoPid = Some(videoPid)
          , videoStreamType = Some(0x02)
          , audioPids = Seq(audioPid)
          , audioStreamTypes = Map(audioPid -> 0x81)
          )
        )
        .runWith(Sink.seq)
        .futureValue

      emitted shouldBe Seq(pusiAudio1, contAudio1, videoKeyframe)
    }

    "alignToIFrame should not count null packets or audio packets toward maxDroppedPackets" in {
      val videoPid = 0x0101
      val audioPid = 0x0102

      val nullPackets = List.fill(5)(MpegTsSync.MPEGTS_NULL_PACKET)
      val audioPackets = (1 to 3).map(c => buildMediaPacket(audioPid, cc = c)).toList
      val nonKeyVideo1 = buildMediaPacket(videoPid, cc = 1)
      val nonKeyVideo2 = buildMediaPacket(videoPid, cc = 2)
      val videoKeyframe = buildKeyframePacket(videoPid, isH264 = false, isGop = false)

      val emitted = Source(nullPackets ++ audioPackets ++ List(nonKeyVideo1, nonKeyVideo2, videoKeyframe))
        .via(
          MpegTsSync.alignToIFrame(
            videoPid = Some(videoPid)
          , maxDroppedPackets = 2
          , videoStreamType = Some(0x02)
          , audioPids = Seq(audioPid)
          , audioStreamTypes = Map(audioPid -> 0x81)
          )
        )
        .runWith(Sink.seq)
        .futureValue

      val _ = emitted.contains(nonKeyVideo1) shouldBe false
      val _ = emitted.contains(nonKeyVideo2) shouldBe false
      emitted shouldBe Seq(videoKeyframe)
    }

    "alignToIFrame should prepend synthesized Sequence Header packet when aligning on GOP header or forced alignment without 0xB3" in {
      val videoPid = 0x0101
      val seqHeader = ByteString(0x00, 0x00, 0x01, 0xB3.toByte, 0x78, 0x04, 0x38, 0x12, 0x34, 0x56, 0x78, 0x9A.toByte)

      // Case A: GOP header (0xB8) without 0xB3 sequence header
      val midGopA = buildMediaPacket(videoPid, cc = 1)
      val gopKey = withCc(buildKeyframePacket(videoPid, isH264 = false, isGop = true), cc = 5)

      val resA = Source(List(midGopA, gopKey))
        .via(
          MpegTsSync.alignToIFrame(
            videoPid = Some(videoPid)
          , videoStreamType = Some(0x02)
          , lockedSeqHeader = Some(seqHeader)
          )
        )
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = resA.length shouldBe (188 * 2)
      val firstPktA = resA.take(188)
      val _ = (((firstPktA(1) & 0x1F) << 8) | (firstPktA(2) & 0xFF)) shouldBe videoPid
      val _ = (firstPktA(3) & 0x0F) shouldBe 4 // (5 - 1) & 0x0F
      val _ = FreezeFramePacer.hasMpeg2SequenceHeader(firstPktA.toArray, 0, 188) shouldBe true
      val secondPktA = resA.drop(188)
      val _ = secondPktA shouldBe gopKey

      // Case B: Forced alignment on maxDroppedPackets = 1 without 0xB3 (gating until PUSI=1)
      val midGopB1 = buildMediaPacket(videoPid, cc = 1)
      val midGopB2 = withCc(buildMediaPacket(videoPid), cc = 2, pusi = true)

      val resB = Source(List(midGopB1, midGopB2))
        .via(
          MpegTsSync.alignToIFrame(
            videoPid = Some(videoPid)
          , maxDroppedPackets = 1
          , videoStreamType = Some(0x02)
          , lockedSeqHeader = Some(seqHeader)
          )
        )
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = resB.length shouldBe (188 * 2)
      val _ = FreezeFramePacer.hasMpeg2SequenceHeader(resB.take(188).toArray, 0, 188) shouldBe true
      resB.drop(188) shouldBe midGopB2
    }

    "cacheFlow should not suppress FreezeFramePacer when only non-video or discarded non-keyframe packets arrive during a stall" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x81)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())

      val (queue, probe) = Source.queue[ByteString](bufferSize = 64)
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = 80.millis
          , freezeTickInterval = 30.millis
          )
        )
        .toMat(Sink.seq)(org.apache.pekko.stream.scaladsl.Keep.both)
        .run()

      val initialKeyframe = buildVideoPesPacket(videoPid, pts = 90000L, cc = 1, isKeyframe = true)
      val initialAudio = buildAudioPesPacket(audioPid, pts = 90000L, cc = 1, withValidSyncword = true)
      val _ = queue.offer(pat ++ pmt ++ initialKeyframe ++ initialAudio)

      (1 to 3).foreach { i =>
        Thread.sleep(60L)
        val pts = 90000L + (i * 2880L)
        val _ = queue.offer(pat ++ pmt ++ buildAudioPesPacket(audioPid, pts = pts, cc = 1 + i, withValidSyncword = true))
      }

      queue.complete()

      val emitted = probe.futureValue.foldLeft(ByteString.empty)(_ ++ _)
      val packetCount = emitted.length / 188
      var videoPacketCount = 0
      var i = 0
      while (i < packetCount) {
        val pkt = emitted.slice(i * 188, (i + 1) * 188)
        val pid = (((pkt(1) & 0x1F) << 8) | (pkt(2) & 0xFF))
        if (pid == videoPid) {
          videoPacketCount += 1
        }
        i += 1
      }
      val _ = videoPacketCount should be > 3
      val cached = cachedHeadersRef.get()
      cached.lockedSeqHeader.isDefined shouldBe true
    }

    "cacheFlow should synthesize catch-up freeze frames on media-clock PTS deficit during sparse video trickle" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x81)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())

      val (queue, probe) = Source.queue[ByteString](bufferSize = 64)
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = 90.millis
          , freezeTickInterval = 25.millis
          )
        )
        .toMat(Sink.seq)(org.apache.pekko.stream.scaladsl.Keep.both)
        .run()

      val initialKeyframe = buildVideoPesPacket(videoPid, pts = 90000L, cc = 1, isKeyframe = true)
      val _ = queue.offer(pat ++ pmt ++ initialKeyframe)

      // Feed 1 sparse keyframe every 60ms (< 90ms freezeThreshold so wall-clock silence never trips),
      // advancing PTS by only 3,003 ticks (33.3ms) per 60ms of wall clock so media-clock deficit exceeds 90ms (8,100 ticks).
      (1 to 5).foreach { i =>
        Thread.sleep(60L)
        val sparsePts = 90000L + (i * 3003L)
        val _ = queue.offer(buildVideoPesPacket(videoPid, pts = sparsePts, cc = 1 + i, isKeyframe = true))
      }
      Thread.sleep(150L)

      queue.complete()

      val emitted = probe.futureValue.foldLeft(ByteString.empty)(_ ++ _)
      val packetCount = emitted.length / 188
      var videoPacketCount = 0
      var i = 0
      while (i < packetCount) {
        val pkt = emitted.slice(i * 188, (i + 1) * 188)
        val pid = (((pkt(1) & 0x1F) << 8) | (pkt(2) & 0xFF))
        if (pid == videoPid) {
          videoPacketCount += 1
        }
        i += 1
      }
      // 6 live single-packet video frames were offered; deficit catch-up must have synthesized additional video packets
      videoPacketCount should be > 6
    }

    "cacheFlow should not let mid-PES 0xB3 bytes lower maxSliceRow or drop bottom 1080i slices (rows 65-68)" in {
      val videoPid = 0x0101
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(videoPid = Some(videoPid), videoStreamType = Some(0x02))
      )

      // 1080i keyframe packet (PUSI = 1, maxSliceRow = 68)
      val keyframe1 = buildVideoPesPacket(videoPid, pts = 90000L, cc = 1, isKeyframe = true)

      // Mid-PES packet (PUSI = 0) containing a false 00 00 01 B3 with 720p dimensions (1280x720 -> row 45)
      val falseMidPesSeqPkt = {
        val arr = Array.fill[Byte](188)(0xAA.toByte)
        arr(0) = 0x47.toByte
        arr(1) = ((videoPid >> 8) & 0x1F).toByte // PUSI = 0
        arr(2) = (videoPid & 0xFF).toByte
        arr(3) = 0x12.toByte
        arr(4) = 0x00.toByte
        arr(5) = 0x00.toByte
        arr(6) = 0x01.toByte
        arr(7) = 0xB3.toByte
        arr(8) = 0x50.toByte // 1280
        arr(9) = 0x02.toByte
        arr(10) = 0xD0.toByte // 720 (45 rows)
        ByteString(arr)
      }

      // Mid-PES packet (PUSI = 0) containing bottom 1080i slices at rows 65 (0x41) and 68 (0x44)
      val bottomSlicesPkt = {
        val arr = Array.fill[Byte](188)(0xAA.toByte)
        arr(0) = 0x47.toByte
        arr(1) = ((videoPid >> 8) & 0x1F).toByte // PUSI = 0
        arr(2) = (videoPid & 0xFF).toByte
        arr(3) = 0x13.toByte
        arr(4) = 0x00.toByte
        arr(5) = 0x00.toByte
        arr(6) = 0x01.toByte
        arr(7) = 0x41.toByte // row 65
        arr(8) = 0x00.toByte
        arr(9) = 0x00.toByte
        arr(10) = 0x01.toByte
        arr(11) = 0x44.toByte // row 68
        ByteString(arr)
      }

      val out = Source(List(keyframe1, falseMidPesSeqPkt, bottomSlicesPkt))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.seq)
        .futureValue

      val _ = out.length shouldBe 3
      // Bottom slices packet must NOT be dropped as null packet or have rows 65/68 clamped
      val _ = out(2) should not be MpegTsSync.MPEGTS_NULL_PACKET
      val _ = out(2).slice(4, 8) shouldBe ByteString(0x00, 0x00, 0x01, 0x41)
      out(2).slice(8, 12) shouldBe ByteString(0x00, 0x00, 0x01, 0x44)
    }

    "cacheFlow should skip redundant CachedHeaders allocations when PAT/PMT repeat with only CC changes" in {
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val updatesCount = new java.util.concurrent.atomic.AtomicInteger(0)

      def withCc(pkt: ByteString, cc: Int): ByteString = {
        val arr = pkt.toArray
        arr(3) = ((arr(3) & 0xF0) | (cc & 0x0F)).toByte
        ByteString.fromArray(arr)
      }

      val pat0 = withCc(buildPatPacket(0x0100), 0)
      val pmt0 = withCc(buildFullPmtPacket(pmtPid = 0x0100, pcrPid = 0x0101, videoPid = 0x0101), 0)
      val pat1 = withCc(pat0, 1)
      val pmt1 = withCc(pmt0, 1)
      val pat2 = withCc(pat0, 2)
      val pmt2 = withCc(pmt0, 2)

      val chunks = List(pat0 ++ pmt0, pat1 ++ pmt1, pat2 ++ pmt2)
      val out = Source(chunks)
        .via(MpegTsSync.cacheFlow(cachedHeadersRef, _ => { val _ = updatesCount.incrementAndGet() }))
        .runWith(Sink.seq)
        .futureValue

      val _ = out.length shouldBe 3
      val _ = updatesCount.get() shouldBe 1
      val _ = (out(0)(3) & 0x0F) shouldBe 0
      val _ = (out(1)(3) & 0x0F) shouldBe 1
      (out(2)(3) & 0x0F) shouldBe 2
    }

    "cacheFlow should compute 100% signal and symbol quality metrics for clean video and audio frames" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x81)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val latestMetricsRef = new AtomicReference[StreamMetrics.WindowSnapshot](StreamMetrics.WindowSnapshot.initial)
      val hlsCollector = new StreamMetrics.HlsCollector()
      hlsCollector.onSegmentCompleted(gapMs = 1950L, isShortRead = false)

      val vFrame1 = buildVideoPesPacket(videoPid, pts = 90000L, cc = 1, isKeyframe = true)
      val vFrame2 = buildVideoPesPacket(videoPid, pts = 93003L, cc = 2, isKeyframe = false, sliceRow = Some(1))
      val vFrame3 = buildVideoPesPacket(videoPid, pts = 96006L, cc = 3, isKeyframe = false, sliceRow = Some(1))
      val aFrame1 = buildAudioPesPacket(audioPid, pts = 90000L, cc = 1)
      val aFrame2 = buildAudioPesPacket(audioPid, pts = 94500L, cc = 2)

      val _ = Source(List(pat, pmt, vFrame1, aFrame1, vFrame2, aFrame2, vFrame3))
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , label = "metrics-clean-test"
          , metricsInterval = 30.seconds
          , hlsCollector = Some(hlsCollector)
          , latestMetricsRef = Some(latestMetricsRef)
          )
        )
        .runWith(Sink.seq)
        .futureValue

      val snap = latestMetricsRef.get()
      val _ = snap.signalQualityPct shouldBe 100.0
      val _ = snap.symbolQualityPct shouldBe 100.0
      val _ = snap.videoFramesClean shouldBe 3L
      val _ = snap.videoFramesTotal shouldBe 3L
      val _ = snap.audioFramesClean shouldBe 2L
      val _ = snap.audioFramesTotal shouldBe 2L
      val _ = snap.keyframes shouldBe 1L
      val _ = snap.tei shouldBe 0L
      val _ = snap.ccErr shouldBe 0L
      val _ = snap.sliceDrops shouldBe 0L
      val _ = snap.ptsScrubs shouldBe 0L
      val _ = snap.ptsAdvanceSec shouldBe (6006.0 / 90000.0 +- 0.001)
      snap.hls.segs shouldBe 1
    }

    "cacheFlow should degrade signalQualityPct and symbolQualityPct when frames experience TEI, CC errors, and slice drops" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x81)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val latestMetricsRef = new AtomicReference[StreamMetrics.WindowSnapshot](StreamMetrics.WindowSnapshot.initial)

      // Frame 1: clean keyframe (cc=1)
      val vFrame1 = buildVideoPesPacket(videoPid, pts = 90000L, cc = 1, isKeyframe = true)
      // Frame 2: starts at cc=2 (PUSI=1), then suffers a CC jump to cc=7 on its continuation packet
      val vFrame2Start = buildVideoPesPacket(videoPid, pts = 93003L, cc = 2, isKeyframe = false, sliceRow = Some(1))
      val vFrame2ContCcGap = buildVideoPesPacket(videoPid, pts = 93003L, pusi = false, cc = 7, sliceRow = Some(2))
      // Frame 3: starts at cc=8 (PUSI=1), then has an out-of-range slice row 0x60 (> maxSliceRow 68) on continuation cc=9
      val vFrame3Start = buildVideoPesPacket(videoPid, pts = 96006L, cc = 8, isKeyframe = false, sliceRow = Some(1))
      val vFrame3BadSlice = buildVideoPesPacket(videoPid, pts = 96006L, pusi = false, cc = 9, sliceRow = Some(0x60))
      // Audio Frame 1: clean (cc=1)
      val aFrame1 = buildAudioPesPacket(audioPid, pts = 90000L, cc = 1)
      // Audio Frame 2: TEI packet (cc=2)
      val aFrame2Tei = {
        val arr = buildAudioPesPacket(audioPid, pts = 92880L, cc = 2).toArray
        arr(1) = (arr(1) | 0x80).toByte
        ByteString(arr)
      }

      val _ = Source(List(pat, pmt, vFrame1, vFrame2Start, vFrame2ContCcGap, vFrame3Start, vFrame3BadSlice, aFrame1, aFrame2Tei))
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , label = "metrics-corrupt-test"
          , metricsInterval = 30.seconds
          , latestMetricsRef = Some(latestMetricsRef)
          )
        )
        .runWith(Sink.seq)
        .futureValue

      val snap = latestMetricsRef.get()
      // 3 video frames: 1 clean (vFrame1), 2 corrupt (vFrame2 CC gap, vFrame3 bad slice) => 33.33%
      // 2 audio frames: 1 clean (aFrame1), 1 corrupt (aFrame2Tei) => 50.0%
      val _ = snap.videoFramesTotal shouldBe 3L
      val _ = snap.videoFramesClean shouldBe 1L
      val _ = snap.audioFramesTotal shouldBe 2L
      val _ = snap.audioFramesClean shouldBe 1L
      val _ = snap.tei shouldBe 1L
      val _ = snap.ccErr should be >= 1L
      val _ = snap.sliceDrops shouldBe 2L
      val _ = snap.signalQualityPct shouldBe ((0.8 * (100.0 / 3.0) + 0.2 * 50.0) +- 0.1)
      snap.symbolQualityPct should be < 100.0
    }

    "cacheFlow should not splice PUSI=0 slices onto previous frame after a CC gap or dropped PUSI=1 packet" in {
      val videoPid = 0x0101
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(videoPid = Some(videoPid), videoStreamType = Some(0x02))
      )

      val iFrameStart = buildVideoPesPacket(videoPid, pts = 90000L, pusi = true, cc = 1, isKeyframe = true)
      // CC jump from 1 -> 5 on a PUSI=0 packet carrying a valid slice row 4 (missing P-frame PUSI=1 picture header in gap)
      val ccGapMidFrameWithSlice = buildVideoPesPacket(videoPid, pts = 90000L, pusi = false, cc = 5, sliceRow = Some(4))
      // Subsequent PUSI=0 packet also carrying a valid slice row 8
      val trailingMidFrameWithSlice = buildVideoPesPacket(videoPid, pts = 90000L, pusi = false, cc = 6, sliceRow = Some(8))
      // Next P-frame PUSI=1 packet with an out-of-bounds slice row 0x60 (> 68)
      val badPusiFrame = buildVideoPesPacket(videoPid, pts = 93003L, pusi = true, cc = 7, sliceRow = Some(0x60))
      // PUSI=0 continuation of the dropped badPusiFrame carrying valid slice row 2
      val orphanSliceAfterBadPusi = buildVideoPesPacket(videoPid, pts = 93003L, pusi = false, cc = 8, sliceRow = Some(2))
      // Clean PUSI=1 frame start with valid slice row 1
      val cleanPusiRecovery = buildVideoPesPacket(videoPid, pts = 96006L, pusi = true, cc = 9, sliceRow = Some(1))

      val out = Source(
        List(
          iFrameStart
        , ccGapMidFrameWithSlice
        , trailingMidFrameWithSlice
        , badPusiFrame
        , orphanSliceAfterBadPusi
        , cleanPusiRecovery
        )
      ).via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.seq)
        .futureValue

      val _ = out.length shouldBe 6
      val _ = (out(0)(3) & 0x0F) shouldBe 0
      val _ = out(1) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = out(2) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = out(3) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = out(4) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = (((out(5)(1) & 0x1F) << 8) | (out(5)(2) & 0xFF)) shouldBe videoPid
      (out(5)(3) & 0x0F) shouldBe 1
    }

    "cacheFlow should ignore single corrupted PAT/PMT packets and require 2 consecutive identical packets before updating locked PIDs" in {
      val pmtPid = 0x0100
      val videoPid = 0x0101
      val audioPid = 0x0102
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val latestMetricsRef = new AtomicReference[StreamMetrics.WindowSnapshot](StreamMetrics.WindowSnapshot.initial)

      val pat = buildPatPacket(pmtPid)
      val goodPmt = buildFullPmtPacketWithAudio(pmtPid, videoPid, videoPid, 0x02, audioPid, 0x81)
      // Single bit-flipped PMT packet advertising bogus audioPid 0x0999
      val corruptedSinglePmt = buildFullPmtPacketWithAudio(pmtPid, videoPid, videoPid, 0x02, 0x0999, 0x81)
      val audio1 = buildAudioPesPacket(audioPid, pts = 90000L, cc = 1)
      val audio2 = buildAudioPesPacket(audioPid, pts = 92880L, cc = 2)

      val out1 = Source(List(pat, goodPmt, corruptedSinglePmt, audio1, audio2))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef, latestMetricsRef = Some(latestMetricsRef)))
        .runWith(Sink.seq)
        .futureValue

      val _ = out1.length shouldBe 5
      // Single corrupted PMT must be rejected and restored to goodPmt (with continuous CC = 1)
      val _ = cachedHeadersRef.get().audioPids shouldBe Seq(audioPid)
      val restoredPmt = out1(2)
      val _ = (restoredPmt(3) & 0x0F) shouldBe 1
      val _ = restoredPmt.drop(4) shouldBe goodPmt.drop(4)
      // Audio frames on 0x0102 must still be tracked cleanly
      val _ = latestMetricsRef.get().audioFramesTotal shouldBe 2L
      val _ = latestMetricsRef.get().audioFramesClean shouldBe 2L

      // Now send 2 consecutive identical updated PMT packets with new audioPid 0x0105
      val updatedPmt1 = withCc(buildFullPmtPacketWithAudio(pmtPid, videoPid, videoPid, 0x02, 0x0105, 0x81), cc = 2)
      val updatedPmt2 = withCc(buildFullPmtPacketWithAudio(pmtPid, videoPid, videoPid, 0x02, 0x0105, 0x81), cc = 3)
      val _ = Source(List(pat, goodPmt, updatedPmt1, updatedPmt2))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef))
        .runWith(Sink.seq)
        .futureValue

      cachedHeadersRef.get().audioPids shouldBe Seq(0x0105)
    }

    "cacheFlow should drop entire multi-packet video frame and PUSI=0 continuation slices when PES PTS or DTS is corrupt" in {
      val videoPid = 0x0101
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(videoPid = Some(videoPid), videoStreamType = Some(0x02))
      )
      val latestMetricsRef = new AtomicReference[StreamMetrics.WindowSnapshot](StreamMetrics.WindowSnapshot.initial)

      val cleanFrame1 = buildVideoPesPacket(videoPid, pts = 90000L, dtsOpt = Some(81000L), pusi = true, cc = 1, isKeyframe = true)
      // Corrupt frame 2: PTS has a bit-flip (+500,000 ticks) while DTS is 84003L, followed by a PUSI=0 slice continuation packet
      val corruptPtsFrameStart = buildVideoPesPacket(videoPid, pts = 590000L, dtsOpt = Some(84003L), pusi = true, cc = 2, sliceRow = Some(1))
      val corruptPtsFrameCont = buildVideoPesPacket(videoPid, pts = 590000L, pusi = false, cc = 3, sliceRow = Some(10))
      // Corrupt frame 3: PTS is normal (96006L) but DTS has a bit-flip (500,000L > PTS), followed by a PUSI=0 slice continuation packet
      val corruptDtsFrameStart = buildVideoPesPacket(videoPid, pts = 96006L, dtsOpt = Some(500000L), pusi = true, cc = 4, sliceRow = Some(1))
      val corruptDtsFrameCont = buildVideoPesPacket(videoPid, pts = 96006L, pusi = false, cc = 5, sliceRow = Some(12))
      // Clean frame 4: valid PTS and DTS
      val cleanFrame4 = buildVideoPesPacket(videoPid, pts = 99009L, dtsOpt = Some(90009L), pusi = true, cc = 6, sliceRow = Some(1))

      val out = Source(
        List(
          cleanFrame1
        , corruptPtsFrameStart
        , corruptPtsFrameCont
        , corruptDtsFrameStart
        , corruptDtsFrameCont
        , cleanFrame4
        )
      ).via(MpegTsSync.cacheFlow(cachedHeadersRef, latestMetricsRef = Some(latestMetricsRef)))
        .runWith(Sink.seq)
        .futureValue

      val _ = out.length shouldBe 6
      val _ = (out(0)(3) & 0x0F) shouldBe 0
      val _ = FreezeFramePacer.readPtsDts(out(0).toArray, 4, 188) shouldBe Some((90000L, Some(81000L)))
      // Both corrupt frames and their PUSI=0 continuation slices must be dropped as null packets
      val _ = out(1) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = out(2) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = out(3) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = out(4) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      // Clean frame 4 recovers with continuous outbound CC = 1 and intact PTS/DTS
      val _ = (((out(5)(1) & 0x1F) << 8) | (out(5)(2) & 0xFF)) shouldBe videoPid
      val _ = (out(5)(3) & 0x0F) shouldBe 1
      val _ = FreezeFramePacer.readPtsDts(out(5).toArray, 4, 188) shouldBe Some((99009L, Some(90009L)))

      val snap = latestMetricsRef.get()
      val _ = snap.ptsScrubs shouldBe 2L
      val _ = snap.videoFramesTotal shouldBe 4L
      snap.videoFramesClean shouldBe 2L
    }

    "cacheFlow should drop audio frame and PUSI=0 continuation when audio PES timestamp is corrupt and recover on next clean PUSI=1" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(
          videoPid = Some(videoPid)
        , videoStreamType = Some(0x02)
        , audioPids = Seq(audioPid)
        , audioStreamTypes = Map(audioPid -> 0x81)
        )
      )
      val latestMetricsRef = new AtomicReference[StreamMetrics.WindowSnapshot](StreamMetrics.WindowSnapshot.initial)

      val v1 = buildVideoPesPacket(videoPid, pts = 90000L, cc = 1, isKeyframe = true)
      val a1 = buildAudioPesPacket(audioPid, pts = 90000L, cc = 1, withValidSyncword = true)
      // Corrupt audio PES packet with PTS outlier (800,000L > 90,000L + 180,000L) despite valid AC-3 syncword, plus PUSI=0 continuation
      val aCorruptStart = buildAudioPesPacket(audioPid, pts = 800000L, cc = 2, withValidSyncword = true)
      val aCorruptCont = withCc(buildMediaPacket(audioPid), cc = 3, pusi = false)
      // Next clean audio PES packet
      val aCleanNext = buildAudioPesPacket(audioPid, pts = 92880L, cc = 4, withValidSyncword = true)

      val out = Source(List(v1, a1, aCorruptStart, aCorruptCont, aCleanNext))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef, latestMetricsRef = Some(latestMetricsRef)))
        .runWith(Sink.seq)
        .futureValue

      val _ = out.length shouldBe 5
      val _ = (out(1)(3) & 0x0F) shouldBe 0
      val _ = out(2) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = out(3) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = (((out(4)(1) & 0x1F) << 8) | (out(4)(2) & 0xFF)) shouldBe audioPid
      val _ = (out(4)(3) & 0x0F) shouldBe 1
      val _ = FreezeFramePacer.readPtsDts(out(4).toArray, 4, 188).map(_._1) shouldBe Some(92880L)

      val snap = latestMetricsRef.get()
      val _ = snap.ptsScrubs shouldBe 1L
      val _ = snap.audioFramesTotal shouldBe 3L
      snap.audioFramesClean shouldBe 2L
    }

    "alignToIFrame should not force alignment on fast-attach in-memory burst of > 8000 non-keyframe packets within maxWait" in {
      val videoPid = 0x0101
      val burstNonKey = (1 to 10000).map(i => withCc(buildMediaPacket(videoPid), cc = i & 0x0F, pusi = (i % 50 == 0))).toList
      val keyframe = buildKeyframePacket(videoPid, isH264 = false, isGop = false)
      val postKey = buildMediaPacket(videoPid, cc = 1)

      val emitted = Source(burstNonKey ++ List(keyframe, postKey))
        .via(
          MpegTsSync.alignToIFrame(
            videoPid = Some(videoPid)
          , videoStreamType = Some(0x02)
          )
        )
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      emitted shouldBe (keyframe ++ postKey)
    }

    "alignToIFrame should measure wall-clock maxWait from first dropped video packet and gate forced alignment on PUSI=1" in {
      val videoPid = 0x0101
      val seqHeader = ByteString(0x00, 0x00, 0x01, 0xB3.toByte, 0x78, 0x04, 0x38, 0x12, 0x34, 0x56, 0x78, 0x9A.toByte)

      val (queue, outFuture) = Source.queue[ByteString](bufferSize = 32)
        .via(
          MpegTsSync.alignToIFrame(
            videoPid = Some(videoPid)
          , videoStreamType = Some(0x02)
          , lockedSeqHeader = Some(seqHeader)
          , maxWait = 60.millis
          )
        )
        .toMat(Sink.seq)(org.apache.pekko.stream.scaladsl.Keep.both)
        .run()

      // 1. Pre-video null packets spanning > maxWait (100ms > 60ms) must not start or expire the video alignment clock
      val _ = queue.offer(MpegTsSync.MPEGTS_NULL_PACKET).isEnqueued shouldBe true
      Thread.sleep(100L)

      // 2. First non-keyframe video packet (PUSI=1) starts firstDroppedVideoNanos at videoWait=0ms -> dropped
      val vFirstDropped = withCc(buildMediaPacket(videoPid), cc = 3, pusi = true)
      val _ = queue.offer(vFirstDropped).isEnqueued shouldBe true

      // 3. Wait past maxWait (60ms) from firstDroppedVideoNanos
      Thread.sleep(75L)

      // 4. Offer a PUSI=0 mid-frame slice packet followed by a PUSI=1 frame start packet and PUSI=0 continuation:
      //    vMidSlice (PUSI=0) must be dropped, and forced alignment must trigger on vPusiFrame (PUSI=1) with synthesized 0xB3 prepended
      val vMidSlice = withCc(buildMediaPacket(videoPid), cc = 4, pusi = false)
      val vPusiFrame = withCc(buildMediaPacket(videoPid), cc = 5, pusi = true)
      val vContSlice = withCc(buildMediaPacket(videoPid), cc = 6, pusi = false)
      val _ = queue.offer(vMidSlice ++ vPusiFrame ++ vContSlice).isEnqueued shouldBe true
      queue.complete()

      val out = outFuture.futureValue.foldLeft(ByteString.empty)(_ ++ _)
      val _ = out.length shouldBe (188 * 3)
      val synthSeqPkt = out.take(188)
      val _ = FreezeFramePacer.hasMpeg2SequenceHeader(synthSeqPkt.toArray, 0, 188) shouldBe true
      val _ = (synthSeqPkt(3) & 0x0F) shouldBe 4 // (5 - 1) & 0x0F
      val _ = out.slice(188, 376) shouldBe vPusiFrame
      out.drop(376) shouldBe vContSlice
    }

    "cacheFlow should re-anchor media clock and keep monotonic PTS when resuming from freeze without spuriously latching deficit" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x81)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val latestMetricsRef = new AtomicReference[StreamMetrics.WindowSnapshot](StreamMetrics.WindowSnapshot.initial)

      val (queue, probe) = Source.queue[ByteString](bufferSize = 64)
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = 80.millis
          , freezeTickInterval = 25.millis
          , latestMetricsRef = Some(latestMetricsRef)
          )
        )
        .toMat(Sink.seq)(org.apache.pekko.stream.scaladsl.Keep.both)
        .run()

      // 1. Start live stream at PTS 90,000
      val _ = queue.offer(
        pat ++ pmt ++
          buildVideoPesPacket(videoPid, pts = 90000L, cc = 1, isKeyframe = true) ++
          buildAudioPesPacket(audioPid, pts = 90000L, cc = 1)
      )

      // 2. Sleep 200ms (> 80ms threshold) so FreezeFramePacer advances lastOutputPts past raw input PTS 96,006
      Thread.sleep(200L)

      // 3. Resume with raw input PTS behind emitted freeze PTS, plus a brief 45ms pause (< 80ms, >= 25ms tick)
      val liveResumeKey = buildVideoPesPacket(videoPid, pts = 96006L, cc = 2, isKeyframe = true)
      val liveResumeAudio = buildAudioPesPacket(audioPid, pts = 96006L, cc = 2)
      val _ = queue.offer(liveResumeKey ++ liveResumeAudio)
      Thread.sleep(45L)
      val liveNextFrame = buildVideoPesPacket(videoPid, pts = 99009L, cc = 3, isKeyframe = false, sliceRow = Some(1))
      val _ = queue.offer(liveNextFrame)
      Thread.sleep(45L)
      val largeJumpFreezeCheck = buildVideoPesPacket(videoPid, pts = 3240000L, cc = 4, isKeyframe = true)

      // Sleep > 80ms to enter freeze a second time and verify a +35s forward jump on resume is NOT scrubbed
      Thread.sleep(130L)
      val _ = queue.offer(largeJumpFreezeCheck)
      queue.complete()

      val emitted = probe.futureValue.foldLeft(ByteString.empty)(_ ++ _)
      val videoPtsSeq = Vector.newBuilder[Long]
      val audioPtsSeq = Vector.newBuilder[Long]
      val videoKeyframeIndices = Vector.newBuilder[Int]
      val count = emitted.length / 188
      var idx = 0
      var vFrameIdx = 0
      while (idx < count) {
        val pkt = emitted.slice(idx * 188, (idx + 1) * 188).toArray
        val pid = ((pkt(1) & 0x1F) << 8) | (pkt(2) & 0xFF)
        val pesOff = FreezeFramePacer.findPesHeaderOffset(pkt, 0)
        if (pesOff >= 0) {
          val pts = FreezeFramePacer.readPesPts(pkt, pesOff, 188)
          if (pts >= 0L) {
            if (pid == videoPid) {
              if (FreezeFramePacer.hasMpeg2SequenceHeader(pkt, 0, 188)) {
                videoKeyframeIndices += vFrameIdx
              }
              videoPtsSeq += pts
              vFrameIdx += 1
            } else if (pid == audioPid) {
              audioPtsSeq += pts
            }
          }
        }
        idx += 1
      }
      val vPts = videoPtsSeq.result()
      val aPts = audioPtsSeq.result()
      val kfIndices = videoKeyframeIndices.result()
      val _ = kfIndices.length shouldBe 3 // initialKeyframe, liveResumeKey, largeJumpFreezeCheck
      val freeze1Count = kfIndices(1) - kfIndices(0) - 1
      val betweenResumeAndCheck = kfIndices(2) - kfIndices(1) - 1
      val _ = freeze1Count should be >= 3 // Stall 1 emitted synthetic freeze frames
      val _ = betweenResumeAndCheck should be >= 4 // Includes liveNextFrame + Stall 2 freeze frames
      // liveNextFrame immediately follows liveResumeKey (+3003) with zero spurious deficit freeze frames during 45ms pause
      val _ = (vPts(kfIndices(1) + 1) - vPts(kfIndices(1))) shouldBe FreezeFramePacer.DefaultVideoStepTicks
      // Every video and audio PTS must be strictly monotonic across both freeze/resume cycles
      val _ = vPts.sliding(2).foreach {
        case Seq(prev, next) => val _ = next should be > prev
        case _ => ()
      }
      val _ = aPts.sliding(2).foreach {
        case Seq(prev, next) => val _ = next should be > prev
        case _ => ()
      }
      // Second resume (+35s gap) must not trigger a single-packet outlier scrub
      latestMetricsRef.get().ptsScrubs shouldBe 0L
    }

    "cacheFlow should scrub backward same-stream segment replay until a new keyframe advances past maxInputVideoPts" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x81)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val latestMetricsRef = new AtomicReference[StreamMetrics.WindowSnapshot](StreamMetrics.WindowSnapshot.initial)

      val v1 = buildVideoPesPacket(videoPid, pts = 90000L, cc = 1, isKeyframe = true)
      val a1 = buildAudioPesPacket(audioPid, pts = 90000L, cc = 1)
      val v2 = buildVideoPesPacket(videoPid, pts = 180000L, cc = 2, isKeyframe = false, sliceRow = Some(1))
      val v3 = buildVideoPesPacket(videoPid, pts = 270000L, cc = 3, isKeyframe = false, sliceRow = Some(1))
      val a3 = buildAudioPesPacket(audioPid, pts = 270000L, cc = 2)

      // Replayed segment: drops back to 150,000..267,000 with keyframe, slices, and audio,
      // an unconfirmed single-packet bit-flip outlier below firstInputVideoPts (9,009L),
      // and a trailing non-keyframe at 273,003 (which must still wait for a clean keyframe after confirmed replay)
      val rKey = buildVideoPesPacket(videoPid, pts = 150000L, cc = 4, isKeyframe = true)
      val rAud1 = buildAudioPesPacket(audioPid, pts = 150000L, cc = 3)
      val rBitFlipOutlier = buildVideoPesPacket(videoPid, pts = 9009L, cc = 5, isKeyframe = true)
      val rLateP = buildVideoPesPacket(videoPid, pts = 240000L, cc = 6, isKeyframe = false, sliceRow = Some(1))
      val rCont = buildVideoPesPacket(videoPid, pts = 240000L, pusi = false, cc = 7, sliceRow = Some(2))
      val rAud2 = buildAudioPesPacket(audioPid, pts = 240000L, cc = 4)
      val rPostNonKey = buildVideoPesPacket(videoPid, pts = 273003L, cc = 8, isKeyframe = false, sliceRow = Some(1))

      // New live keyframe and audio past maxInputVideoPts (270,000)
      val liveKey = buildVideoPesPacket(videoPid, pts = 276006L, cc = 9, isKeyframe = true)
      val liveAudio = buildAudioPesPacket(audioPid, pts = 276006L, cc = 5)

      val out = Source(List(pat, pmt, v1, a1, v2, v3, a3, rKey, rAud1, rBitFlipOutlier, rLateP, rCont, rAud2, rPostNonKey, liveKey, liveAudio))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef, latestMetricsRef = Some(latestMetricsRef)))
        .runWith(Sink.seq)
        .futureValue

      val _ = out.length shouldBe 16
      // Initial packets emitted cleanly: indices 2..6
      val _ = FreezeFramePacer.readPesPts(out(2).toArray, 4, 188) shouldBe 90000L
      val _ = FreezeFramePacer.readPesPts(out(4).toArray, 4, 188) shouldBe 180000L
      val _ = FreezeFramePacer.readPesPts(out(5).toArray, 4, 188) shouldBe 270000L
      // Every replayed video/audio packet, unconfirmed outlier, and trailing non-keyframe must become null packet: indices 7..13
      (7 to 13).foreach { i =>
        val _ = out(i) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      }
      // Resumes cleanly on liveKey (index 14) and liveAudio (index 15) with continuous outbound CC and monotonic PTS
      val _ = (out(14)(3) & 0x0F) shouldBe 3
      val _ = FreezeFramePacer.readPesPts(out(14).toArray, 4, 188) shouldBe 276006L
      val _ = (out(15)(3) & 0x0F) shouldBe 2
      val _ = FreezeFramePacer.readPesPts(out(15).toArray, 4, 188) shouldBe 276006L
      latestMetricsRef.get().ptsScrubs should be >= 4L
    }

    "cacheFlow should keep FreezeFramePacer active when replayed or CC-corrupted keyframes arrive during freeze and resume only on clean new live keyframe" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x81)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())

      val (queue, probe) = Source.queue[ByteString](bufferSize = 64)
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = 80.millis
          , freezeTickInterval = 25.millis
          )
        )
        .toMat(Sink.seq)(org.apache.pekko.stream.scaladsl.Keep.both)
        .run()

      val _ = queue.offer(
        pat ++ pmt ++
          buildVideoPesPacket(videoPid, pts = 90000L, cc = 1, isKeyframe = true) ++
          buildVideoPesPacket(videoPid, pts = 270000L, cc = 2, isKeyframe = false, sliceRow = Some(1))
      )
      Thread.sleep(160L)

      // Offer replayed keyframe (150,000 < max 270,000) and CC-corrupted keyframe (cc=9 jump at 271,000):
      // both must be dropped while frozen, never breaking freeze or emitting 150,000 / 271,000
      val _ = queue.offer(
        buildVideoPesPacket(videoPid, pts = 150000L, cc = 3, isKeyframe = true) ++
          buildAudioPesPacket(audioPid, pts = 150000L, cc = 1) ++
          buildVideoPesPacket(videoPid, pts = 271000L, cc = 9, isKeyframe = true)
      )
      Thread.sleep(50L)
      // Offer genuine clean new live keyframe past 270,000 with continuous CC = 10
      val _ = queue.offer(buildVideoPesPacket(videoPid, pts = 273003L, cc = 10, isKeyframe = true))
      queue.complete()

      val emitted = probe.futureValue.foldLeft(ByteString.empty)(_ ++ _)
      val videoPtsSeq = Vector.newBuilder[Long]
      val audioPtsSeq = Vector.newBuilder[Long]
      var i = 0
      while (i < emitted.length / 188) {
        val pkt = emitted.slice(i * 188, (i + 1) * 188).toArray
        val pid = ((pkt(1) & 0x1F) << 8) | (pkt(2) & 0xFF)
        val pesOff = FreezeFramePacer.findPesHeaderOffset(pkt, 0)
        if (pesOff >= 0) {
          val pts = FreezeFramePacer.readPesPts(pkt, pesOff, 188)
          if (pts >= 0L) {
            if (pid == videoPid) videoPtsSeq += pts
            else if (pid == audioPid) audioPtsSeq += pts
          }
        }
        i += 1
      }
      val vPts = videoPtsSeq.result()
      val _ = vPts should not contain 150000L
      val _ = vPts should not contain 271000L
      val _ = audioPtsSeq.result() should not contain 150000L
      vPts.sliding(2).foreach {
        case Seq(prev, next) => val _ = next should be > prev
        case _ => ()
      }
    }

    "cacheFlow should reset replay watermarks and rebase cleanly across MPEGTS_DISCONTINUITY_PACKET" in {
      val videoPid = 0x0101
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(videoPid = Some(videoPid), videoStreamType = Some(0x02))
      )
      val latestMetricsRef = new AtomicReference[StreamMetrics.WindowSnapshot](StreamMetrics.WindowSnapshot.initial)

      val v1 = buildVideoPesPacket(videoPid, pts = 1000000L, cc = 1, isKeyframe = true)
      val v2 = buildVideoPesPacket(videoPid, pts = 1003003L, cc = 2, isKeyframe = false, sliceRow = Some(1))
      // Discontinuity followed by new session starting at lower PTS (500,000) within old epoch window
      val newKey = buildVideoPesPacket(videoPid, pts = 500000L, cc = 0, isKeyframe = true)
      val newNext = buildVideoPesPacket(videoPid, pts = 503003L, cc = 1, isKeyframe = false, sliceRow = Some(1))

      val out = Source(List(v1, v2, MpegTsSync.MPEGTS_DISCONTINUITY_PACKET, newKey, newNext))
        .via(MpegTsSync.cacheFlow(cachedHeadersRef, latestMetricsRef = Some(latestMetricsRef)))
        .runWith(Sink.seq)
        .futureValue

      val _ = out.length shouldBe 5
      val _ = FreezeFramePacer.readPesPts(out(0).toArray, 4, 188) shouldBe 1000000L
      val _ = FreezeFramePacer.readPesPts(out(1).toArray, 4, 188) shouldBe 1003003L
      val _ = out(2) shouldBe MpegTsSync.MPEGTS_NULL_PACKET
      val _ = FreezeFramePacer.readPesPts(out(3).toArray, 4, 188) shouldBe 1006006L
      val _ = FreezeFramePacer.readPesPts(out(4).toArray, 4, 188) shouldBe 1009009L
      latestMetricsRef.get().ptsScrubs shouldBe 0L
    }

    "cacheFlow should trigger onAudioLossRetune when primary audio PTS drifts beyond 2s during live video" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x81)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val latestMetricsRef = new AtomicReference[StreamMetrics.WindowSnapshot](StreamMetrics.WindowSnapshot.initial)
      val virtualNowNanos = new java.util.concurrent.atomic.AtomicLong(10_000_000_000L)
      val retuneDetails = new java.util.concurrent.CopyOnWriteArrayList[String]()

      val chunks = Vector.newBuilder[ByteString]
      chunks += (
        pat ++ pmt ++
          buildVideoPesPacket(videoPid, pts = 900000L, cc = 0, isKeyframe = true) ++
          buildAudioPesPacket(audioPid, pts = 900000L, cc = 0) ++
          buildVideoPesPacket(videoPid, pts = 903003L, cc = 1, isKeyframe = false, sliceRow = Some(1)) ++
          buildAudioPesPacket(audioPid, pts = 903003L, cc = 1)
      )
      var i = 0
      while (i < 15) {
        val vPts = 906006L + (i.toLong * 3003L)
        val driftedAudioPts = vPts - 500000L
        chunks += (
          buildVideoPesPacket(videoPid, pts = vPts, cc = (2 + i) & 0x0F, isKeyframe = (i % 5 == 0), sliceRow = Some(1)) ++
            buildAudioPesPacket(audioPid, pts = driftedAudioPts, cc = (2 + i) & 0x0F)
        )
        i += 1
      }

      val _ = Source(chunks.result())
        .map { chunk =>
          val _ = virtualNowNanos.addAndGet(100_000_000L)
          chunk
        }
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = Duration.Zero
          , latestMetricsRef = Some(latestMetricsRef)
          , audioLossTimeout = 1.second
          , onAudioLossRetune = detail => { val _ = retuneDetails.add(detail) }
          , minLiveVideoFramesForAudioLoss = 10L
          , clockNanos = () => virtualNowNanos.get()
          )
        )
        .runWith(Sink.ignore)
        .futureValue

      val _ = retuneDetails.size() shouldBe 1
      val _ = retuneDetails.get(0) should include("ptsScrubbedAudio=")
      val _ = retuneDetails.get(0) should include("droppedAudioFrames=")
      latestMetricsRef.get().ptsScrubs should be >= 15L
    }

    "cacheFlow should trigger onAudioLossRetune when primary audio disappears completely after clean audio" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x81)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val virtualNowNanos = new java.util.concurrent.atomic.AtomicLong(20_000_000_000L)
      val retuneDetails = new java.util.concurrent.CopyOnWriteArrayList[String]()

      val chunks = Vector.newBuilder[ByteString]
      chunks += (
        pat ++ pmt ++
          buildVideoPesPacket(videoPid, pts = 900000L, cc = 0, isKeyframe = true) ++
          buildAudioPesPacket(audioPid, pts = 900000L, cc = 0)
      )
      var i = 0
      while (i < 15) {
        chunks += buildVideoPesPacket(videoPid, pts = 903003L + (i.toLong * 3003L), cc = (1 + i) & 0x0F, isKeyframe = (i % 5 == 0), sliceRow = Some(1))
        i += 1
      }

      val _ = Source(chunks.result())
        .map { chunk =>
          val _ = virtualNowNanos.addAndGet(100_000_000L)
          chunk
        }
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = Duration.Zero
          , audioLossTimeout = 1.second
          , onAudioLossRetune = detail => { val _ = retuneDetails.add(detail) }
          , minLiveVideoFramesForAudioLoss = 10L
          , clockNanos = () => virtualNowNanos.get()
          )
        )
        .runWith(Sink.ignore)
        .futureValue

      val _ = retuneDetails.size() shouldBe 1
      retuneDetails.get(0) should include("droppedAudioFrames=0")
    }

    "cacheFlow should bridge sustained live-video audio wedge with silent ADTS filler while keeping AudioLossMonitor and metrics honest" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x0F)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val latestMetricsRef = new AtomicReference[StreamMetrics.WindowSnapshot](StreamMetrics.WindowSnapshot.initial)
      val virtualNowNanos = new java.util.concurrent.atomic.AtomicLong(50_000_000_000L)
      val retuneDetails = new java.util.concurrent.CopyOnWriteArrayList[String]()

      val chunks = Vector.newBuilder[ByteString]
      // Start clean so ADTS 48 kHz format and initial audio PTS are learned
      chunks += (
        pat ++ pmt ++
          buildVideoPesPacket(videoPid, pts = 900000L, cc = 0, isKeyframe = true) ++
          buildAdtsAudioPesPacket(audioPid, pts = 900000L, cc = 0) ++
          buildVideoPesPacket(videoPid, pts = 903003L, cc = 1, isKeyframe = false, sliceRow = Some(1)) ++
          buildAdtsAudioPesPacket(audioPid, pts = 901920L, cc = 1)
      )

      // 90 frames (~3.0s) of live 30fps video while Tablo audio PTS is wedged -500,000 ticks behind (scrubbed)
      var i = 0
      while (i < 90) {
        val vPts = 906006L + (i.toLong * 3003L)
        val wedgedAudioPts = vPts - 500000L
        chunks += (
          buildVideoPesPacket(videoPid, pts = vPts, cc = (2 + i) & 0x0F, isKeyframe = (i % 15 == 0), sliceRow = Some(1)) ++
            buildAdtsAudioPesPacket(audioPid, pts = wedgedAudioPts, cc = (2 + i) & 0x0F)
        )
        i += 1
      }

      // Live audio recovers cleanly at current video PTS
      val recoveryVideoPts = 906006L + (90L * 3003L)
      chunks += (
        buildVideoPesPacket(videoPid, pts = recoveryVideoPts, cc = 12, isKeyframe = true) ++
          buildAdtsAudioPesPacket(audioPid, pts = recoveryVideoPts - 3000L, cc = 12) ++
          buildAdtsAudioPesPacket(audioPid, pts = recoveryVideoPts - 1080L, cc = 13)
      )

      val emitted = Source(chunks.result())
        .map { chunk =>
          val _ = virtualNowNanos.addAndGet(33_366_667L)
          chunk
        }
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = 10.seconds
          , freezeTickInterval = 10.seconds
          , latestMetricsRef = Some(latestMetricsRef)
          , audioLossTimeout = 1.second
          , onAudioLossRetune = detail => { val _ = retuneDetails.add(detail) }
          , minLiveVideoFramesForAudioLoss = 10L
          , clockNanos = () => virtualNowNanos.get()
          )
        )
        .runWith(Sink.seq)
        .futureValue
        .foldLeft(ByteString.empty)(_ ++ _)

      // AudioLossMonitor must STILL detect the sustained audio wedge and trigger retune!
      val _ = retuneDetails.size() shouldBe 1
      val _ = retuneDetails.get(0) should include("ptsScrubbedAudio=")

      // Metrics must still report the 90 scrubbed live audio packets honestly (not inflated by silent filler)
      val snap = latestMetricsRef.get()
      val _ = snap.ptsScrubs should be >= 90L
      val _ = snap.audioFramesClean should be <= 5L

      // Inspect emitted audio packets: strictly continuous CC, strictly monotonic PTS, no gap > 2.0s, bridged to within 300ms of recovery video!
      val pktCount = emitted.length / 188
      val audioPtsList = scala.collection.mutable.ArrayBuffer.empty[Long]
      var lastAudioCc = -1
      var p = 0
      while (p < pktCount) {
        val pkt = emitted.slice(p * 188, (p + 1) * 188).toArray
        val pid = ((pkt(1) & 0x1F) << 8) | (pkt(2) & 0xFF)
        if (pid == audioPid) {
          val cc = pkt(3) & 0x0F
          if (lastAudioCc >= 0) {
            val _ = cc shouldBe ((lastAudioCc + 1) & 0x0F)
          }
          lastAudioCc = cc
          if ((pkt(1) & 0x40) != 0) {
            val pesOff = FreezeFramePacer.findPesHeaderOffset(pkt, 0)
            if (pesOff >= 0) {
              val pts = FreezeFramePacer.readPesPts(pkt, pesOff, 188)
              if (pts >= 0L) audioPtsList += pts
            }
          }
        }
        p += 1
      }

      // ~3.0s at 46.875 fps -> well over 100 silent ADTS frames emitted during the 3s wedge
      val _ = audioPtsList.size should be >= 120
      var j = 1
      while (j < audioPtsList.size) {
        val diff = audioPtsList(j) - audioPtsList(j - 1)
        val _ = diff should be > 0L
        val _ = diff should be <= 27000L // max step <= 300ms (250ms headroom splice on live resume)
        j += 1
      }
      audioPtsList.last shouldBe (recoveryVideoPts - 1080L)
    }

    "cacheFlow should not inject live audio gap-fill during healthy playback with normal 300ms A/V interleaving" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x0F)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())

      val packets = Vector.newBuilder[ByteString]
      packets += pat
      packets += pmt
      // 45 frames (~1.5s) where live audio naturally lags video by 300ms (27,000 ticks)
      var i = 0
      while (i < 45) {
        val vPts = 900000L + (i.toLong * 3003L)
        packets += buildVideoPesPacket(videoPid, pts = vPts, cc = i & 0x0F, isKeyframe = (i % 15 == 0), sliceRow = Some(1))
        packets += buildAdtsAudioPesPacket(audioPid, pts = vPts - 27000L, cc = i & 0x0F)
        i += 1
      }

      val emitted = Source(packets.result())
        .via(MpegTsSync.cacheFlow(cachedHeadersRef, freezeThreshold = 10.seconds, freezeTickInterval = 10.seconds))
        .runWith(Sink.seq)
        .futureValue
        .foldLeft(ByteString.empty)(_ ++ _)

      // Exactly 2 + 90 = 92 packets emitted (zero synthetic audio filler injected)
      (emitted.length / 188) shouldBe 92
    }

    "cacheFlow should not falsely trigger onAudioLossRetune when secondary audio PID fails while primary audio is clean" in {
      val videoPid = 0x0101
      val primaryAudioPid = 0x0102
      val secondaryAudioPid = 0x0103
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(
          videoPid = Some(videoPid)
        , videoStreamType = Some(0x02)
        , audioPids = Seq(primaryAudioPid, secondaryAudioPid)
        , audioStreamTypes = Map(primaryAudioPid -> 0x81, secondaryAudioPid -> 0x81)
        )
      )
      val virtualNowNanos = new java.util.concurrent.atomic.AtomicLong(30_000_000_000L)
      val retuneDetails = new java.util.concurrent.CopyOnWriteArrayList[String]()

      val chunks = (0 until 20).map { i =>
        val vPts = 900000L + (i.toLong * 3003L)
        buildVideoPesPacket(videoPid, pts = vPts, cc = i & 0x0F, isKeyframe = (i == 0), sliceRow = Some(1)) ++
          buildAudioPesPacket(primaryAudioPid, pts = vPts, cc = i & 0x0F) ++
          buildAudioPesPacket(secondaryAudioPid, pts = vPts - 500000L, cc = i & 0x0F)
      }

      val _ = Source(chunks)
        .map { chunk =>
          val _ = virtualNowNanos.addAndGet(100_000_000L)
          chunk
        }
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = Duration.Zero
          , audioLossTimeout = 1.second
          , onAudioLossRetune = detail => { val _ = retuneDetails.add(detail) }
          , minLiveVideoFramesForAudioLoss = 5L
          , clockNanos = () => virtualNowNanos.get()
          )
        )
        .runWith(Sink.ignore)
        .futureValue

      retuneDetails.size() shouldBe 0
    }

    "cacheFlow should not falsely trigger onAudioLossRetune across freeze-frame pacing recovery" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x81)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val retuneDetails = new java.util.concurrent.CopyOnWriteArrayList[String]()

      val (queue, done) = Source.queue[ByteString](bufferSize = 32)
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = 80.millis
          , freezeTickInterval = 25.millis
          , audioLossTimeout = 120.millis
          , onAudioLossRetune = detail => { val _ = retuneDetails.add(detail) }
          , minLiveVideoFramesForAudioLoss = 2L
          )
        )
        .toMat(Sink.ignore)(org.apache.pekko.stream.scaladsl.Keep.both)
        .run()

      val _ = queue.offer(
        pat ++ pmt ++
          buildVideoPesPacket(videoPid, pts = 90000L, cc = 0, isKeyframe = true) ++
          buildAudioPesPacket(audioPid, pts = 90000L, cc = 0)
      )
      Thread.sleep(180L)
      val _ = queue.offer(
        buildVideoPesPacket(videoPid, pts = 117000L, cc = 1, isKeyframe = true) ++
          buildAudioPesPacket(audioPid, pts = 117000L, cc = 1) ++
          buildVideoPesPacket(videoPid, pts = 120003L, cc = 2, isKeyframe = false, sliceRow = Some(1)) ++
          buildAudioPesPacket(audioPid, pts = 120003L, cc = 2)
      )
      queue.complete()
      val _ = done.futureValue
      retuneDetails.size() shouldBe 0
    }

    "ResilientHlsSource and MpegTsSync.cacheFlow should cold-retune on sustained audio loss and restore live audio" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x81)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val collector = new StreamMetrics.HlsCollector()
      val retuneTrigger = new ResilientHlsSource.RetuneTrigger()
      val attempts = new java.util.concurrent.atomic.AtomicInteger(0)
      val virtualNowNanos = new java.util.concurrent.atomic.AtomicLong(50_000_000_000L)

      val factory = () => {
        val attempt = attempts.incrementAndGet()
        if (attempt == 1) {
          val init = pat ++ pmt ++
            buildVideoPesPacket(videoPid, pts = 900000L, cc = 0, isKeyframe = true) ++
            buildAudioPesPacket(audioPid, pts = 900000L, cc = 0)
          val wedged = (1 to 30).map { i =>
            val vPts = 900000L + (i.toLong * 3003L)
            buildVideoPesPacket(videoPid, pts = vPts, cc = i & 0x0F, isKeyframe = (i % 5 == 0), sliceRow = Some(1)) ++
              buildAudioPesPacket(audioPid, pts = vPts - 500000L, cc = i & 0x0F)
          }
          Source(init +: wedged).map { chunk =>
            val _ = virtualNowNanos.addAndGet(150_000_000L)
            chunk
          }.concat(Source.never)
        } else {
          val recovered = (0 until 6).map { i =>
            val pts = 500000L + (i.toLong * 3003L)
            buildVideoPesPacket(videoPid, pts = pts, cc = i & 0x0F, isKeyframe = (i == 0), sliceRow = Some(1)) ++
              buildAudioPesPacket(audioPid, pts = pts, cc = i & 0x0F)
          }
          Source(recovered).map { chunk =>
            val _ = virtualNowNanos.addAndGet(100_000_000L)
            chunk
          }.concat(Source.never)
        }
      }

      val probe = ResilientHlsSource(
        streamFactory = factory
      , streamName = "test-audio-loss-e2e"
      , tuneTimeout = 2.seconds
      , retryDelay = 50.millis
      , maxRetryDelay = 1.second
      , recoveryTimeout = 5.seconds
      , slateThreshold = 10.seconds
      , enableSlateVideo = false
      , resumePrefixSupplier = () => Some(cachedHeadersRef.get().syncPrefix)
      , videoPidSupplier = () => cachedHeadersRef.get().videoPid
      , videoStreamTypeSupplier = () => cachedHeadersRef.get().videoStreamType
      , audioPidsSupplier = () => cachedHeadersRef.get().audioPids
      , audioStreamTypesSupplier = () => cachedHeadersRef.get().audioStreamTypes
      , metricsCollector = Some(collector)
      , retuneTrigger = Some(retuneTrigger)
      )
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = Duration.Zero
          , hlsCollector = Some(collector)
          , audioLossTimeout = 1.second
          , onAudioLossRetune = detail => { val _ = retuneTrigger.trigger(HlsError.SustainedAudioLoss(detail)) }
          , minLiveVideoFramesForAudioLoss = 8L
          , clockNanos = () => virtualNowNanos.get()
          )
        )
        .runWith(org.apache.pekko.stream.testkit.scaladsl.TestSink[ByteString]())

      val _ = probe.ensureSubscription()
      var postRetuneAudioCount = 0
      var iterations = 0
      while (postRetuneAudioCount < 3 && iterations < 200) {
        val chunk = probe.requestNext(3.seconds)
        if (attempts.get() >= 2) {
          var off = 0
          while (off + 188 <= chunk.length) {
            val pid = ((chunk(off + 1) & 0x1F) << 8) | (chunk(off + 2) & 0xFF)
            val pusi = (chunk(off + 1) & 0x40) != 0
            if (pid == audioPid && pusi) {
              postRetuneAudioCount += 1
            }
            off += 188
          }
        }
        iterations += 1
      }

      val _ = probe.cancel()
      val _ = attempts.get() shouldBe 2
      val _ = collector.currentWindowStats().retunes shouldBe 1L
      postRetuneAudioCount should be >= 3
    }

    "cacheFlow should invoke onFreezeStateChanged on freeze activation and live keyframe resumption" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(0x0100, videoPid, videoPid, 0x02, audioPid, 0x81)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val transitions = new java.util.concurrent.CopyOnWriteArrayList[Boolean]()

      val (queue, done) = Source.queue[ByteString](bufferSize = 32)
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = 80.millis
          , freezeTickInterval = 25.millis
          , onFreezeStateChanged = frozen => { val _ = transitions.add(frozen) }
          )
        )
        .toMat(Sink.ignore)(org.apache.pekko.stream.scaladsl.Keep.both)
        .run()

      val _ = queue.offer(
        pat ++ pmt ++
          buildVideoPesPacket(videoPid, pts = 90000L, cc = 0, isKeyframe = true) ++
          buildAudioPesPacket(audioPid, pts = 90000L, cc = 0)
      )
      Thread.sleep(160L)
      val _ = queue.offer(
        buildVideoPesPacket(videoPid, pts = 117000L, cc = 1, isKeyframe = true) ++
          buildAudioPesPacket(audioPid, pts = 117000L, cc = 1)
      )
      queue.complete()
      val _ = done.futureValue

      val _ = transitions.size() shouldBe 2
      val _ = transitions.get(0) shouldBe true
      transitions.get(1) shouldBe false
    }

    "primeClientSource should cold-tune prime ADTS audio before video keyframe when audio arrives 2000 packets later (ABC 9.1 simulation)" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(
        pmtPid = 0x0100
      , pcrPid = videoPid
      , videoPid = videoPid
      , videoStreamType = 0x02
      , audioPid = audioPid
      , audioStreamType = 0x0F
      )
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val primedCount = new java.util.concurrent.atomic.AtomicInteger(0)

      val keyDts = 900000L // 10.000s
      val keyPts = 902970L // 10.033s
      val firstAudioPts = 904770L // 10.053s

      val videoPackets = (0 until 2000).map { i =>
        buildVideoPesPacket(
          pid = videoPid
        , pts = if (i == 0) keyPts else keyPts + ((i / 100).toLong * 3003L)
        , dtsOpt = if (i == 0) Some(keyDts) else None
        , pusi = i == 0 || (i % 100 == 0)
        , cc = i & 0x0F
        , isKeyframe = i == 0
        , sliceRow = Some(1)
        )
      }
      val firstAudio = buildAdtsAudioPesPacket(audioPid, pts = firstAudioPts, cc = 0)

      val rawChunks = Vector(pat ++ pmt) ++ videoPackets.grouped(250).map(_.foldLeft(ByteString.empty)(_ ++ _)) ++ Vector(firstAudio)
      val sanitizedSource = Source(rawChunks).via(
        MpegTsSync.cacheFlow(
          cachedHeadersRef
        , freezeThreshold = Duration.Zero
        , audioLossTimeout = Duration.Zero
        )
      )

      val clientBytes = MpegTsSync.primeClientSource(
        sanitizedSource
      , cachedHeadersRef
      , primeAudioBeforeKeyframe = true
      , preAudioMaxPackets = 4096
      , onAudioPrimed = () => { val _ = primedCount.incrementAndGet() }
      ).runWith(Sink.fold(ByteString.empty)(_ ++ _)).futureValue

      val _ = primedCount.get() shouldBe 1
      val totalPkts = clientBytes.length / 188
      val _ = (clientBytes.length % 188) shouldBe 0

      val lastCcByPid = scala.collection.mutable.Map.empty[Int, Int]
      var firstPatIdx = -1
      var firstPmtIdx = -1
      var firstVideoIdx = -1
      var videoCount = 0
      val audioPackets = scala.collection.mutable.ArrayBuffer.empty[(Int, Long)]

      var idx = 0
      while (idx < totalPkts) {
        val pkt = clientBytes.slice(idx * 188, (idx + 1) * 188).toArray
        val pid = ((pkt(1) & 0x1F) << 8) | (pkt(2) & 0xFF)
        val afc = (pkt(3) & 0x30) >> 4
        val cc = pkt(3) & 0x0F
        if (pid != MpegTsSync.NullPid) {
          val isDisc = (afc == 2 || afc == 3) && (pkt(4) & 0xFF) >= 1 && (pkt(5) & 0x80) != 0
          if (isDisc) {
            val _ = lastCcByPid.remove(pid)
          } else if (afc == 1 || afc == 3) {
            lastCcByPid.get(pid).foreach { prev =>
              val _ = cc shouldBe ((prev + 1) & 0x0F)
            }
            val _ = lastCcByPid.put(pid, cc)
          }
        }
        if (pid == 0 && firstPatIdx < 0) firstPatIdx = idx
        if (pid == 0x0100 && firstPmtIdx < 0) firstPmtIdx = idx
        if (pid == videoPid) {
          if (firstVideoIdx < 0) firstVideoIdx = idx
          videoCount += 1
        }
        if (pid == audioPid) {
          val pesOff = FreezeFramePacer.findPesHeaderOffset(pkt, 0)
          val pts = if (pesOff >= 0) FreezeFramePacer.readPesPts(pkt, pesOff, 188) else -1L
          audioPackets += ((idx, pts))
        }
        idx += 1
      }

      val _ = firstPatIdx should be >= 0
      val _ = firstPmtIdx should be > firstPatIdx
      val _ = firstVideoIdx should be > firstPmtIdx
      val _ = videoCount shouldBe 2000
      val _ = audioPackets.size shouldBe 2
      val (primerIdx, primerPts) = audioPackets(0)
      val (liveAudioIdx, liveAudioPts) = audioPackets(1)
      val _ = primerIdx should be < firstVideoIdx
      val _ = primerIdx should be > firstPmtIdx
      val _ = primerPts should be < keyDts
      val _ = liveAudioIdx should be > firstVideoIdx
      liveAudioPts shouldBe firstAudioPts
    }

    "primeClientSource should immediately prime audio from warm CachedHeaders.audioFormats without waiting" in {
      val videoPid = 256
      val audioPid = 257
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(
        pmtPid = 0x0100
      , pcrPid = videoPid
      , videoPid = videoPid
      , videoStreamType = 0x02
      , audioPid = audioPid
      , audioStreamType = 0x0F
      )
      val adtsHeader = ByteString(0xFF.toByte, 0xF1.toByte, 0x4C.toByte, 0x80.toByte, 0x01.toByte, 0xA1.toByte, 0x00.toByte)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(
          pat = Some(pat)
        , pmt = Some(pmt)
        , pcrPid = Some(videoPid)
        , videoPid = Some(videoPid)
        , videoStreamType = Some(0x02)
        , audioPids = Seq(audioPid)
        , audioStreamTypes = Map(audioPid -> 0x0F)
        , audioFormats = Map(audioPid -> FreezeFramePacer.AdtsFormat(adtsHeader))
        )
      )
      val primedCount = new java.util.concurrent.atomic.AtomicInteger(0)

      val keyDts = 900000L
      val keyPts = 902970L
      val videoKey = buildVideoPesPacket(videoPid, pts = keyPts, dtsOpt = Some(keyDts), isKeyframe = true)
      val followVideo = buildVideoPesPacket(videoPid, pts = keyPts + 3003L, cc = 1, sliceRow = Some(1))

      // Stream contains NO audio packets at all; warm-cache priming must still emit primer immediately
      val out = MpegTsSync.primeClientSource(
        Source(List(videoKey, followVideo))
      , cachedHeadersRef
      , primeAudioBeforeKeyframe = true
      , preAudioMaxPackets = 4096
      , onAudioPrimed = () => { val _ = primedCount.incrementAndGet() }
      ).runWith(Sink.fold(ByteString.empty)(_ ++ _)).futureValue

      val _ = primedCount.get() shouldBe 1
      val syncPrefixLen = cachedHeadersRef.get().syncPrefix.length
      val primerPkt = out.slice(syncPrefixLen, syncPrefixLen + 188).toArray
      val primerPid = ((primerPkt(1) & 0x1F) << 8) | (primerPkt(2) & 0xFF)
      val _ = primerPid shouldBe audioPid
      val pesOff = FreezeFramePacer.findPesHeaderOffset(primerPkt, 0)
      val _ = pesOff should be >= 0
      val primerPts = FreezeFramePacer.readPesPts(primerPkt, pesOff, 188)
      val _ = primerPts shouldBe (keyDts - (2L * 1920L))
      val firstVideoPkt = out.slice(syncPrefixLen + 188, syncPrefixLen + 376).toArray
      (((firstVideoPkt(1) & 0x1F) << 8) | (firstVideoPkt(2) & 0xFF)) shouldBe videoPid
    }

    "alignToIFrame should fail open when preAudioMaxPackets cap is reached without audio" in {
      val videoPid = 256
      val audioPid = 257
      val key = buildVideoPesPacket(videoPid, pts = 902970L, dtsOpt = Some(900000L), cc = 0, isKeyframe = true)
      val p1 = buildVideoPesPacket(videoPid, pts = 905973L, cc = 1, sliceRow = Some(1))
      val p2 = buildVideoPesPacket(videoPid, pts = 908976L, cc = 2, sliceRow = Some(1))
      val primedCount = new java.util.concurrent.atomic.AtomicInteger(0)

      val probe = Source(List(key, p1, p2))
        .concat(Source.never)
        .via(
          MpegTsSync.alignToIFrame(
            videoPid = Some(videoPid)
          , videoStreamType = Some(0x02)
          , audioPids = Seq(audioPid)
          , audioStreamTypes = Map(audioPid -> 0x0F)
          , primeAudioBeforeKeyframe = true
          , preAudioMaxPackets = 3
          , onAudioPrimed = () => { val _ = primedCount.incrementAndGet() }
          )
        )
        .runWith(org.apache.pekko.stream.testkit.scaladsl.TestSink[ByteString]())

      val _ = probe.request(1)
      val emitted = probe.expectNext(1.second)
      val _ = probe.cancel()

      val _ = primedCount.get() shouldBe 0
      emitted shouldBe (key ++ p1 ++ p2)
    }

    "RecentGopBuffer and primeClientSource should fast-attach mid-GOP with zero missing packets, zero duplicates, and continuous CC" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(
        pmtPid = 0x0100
      , pcrPid = videoPid
      , videoPid = videoPid
      , videoStreamType = 0x02
      , audioPid = audioPid
      , audioStreamType = 0x0F
      )
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val gopBuffer = new RecentGopBuffer(maxGops = 2, maxBytes = 1024 * 1024, maxDurationTicks = 405000L)

      val rawChunks = Vector(
        pat ++ pmt ++ buildVideoPesPacket(videoPid, pts = 90000L, cc = 0, isKeyframe = true) ++ buildAdtsAudioPesPacket(audioPid, pts = 90000L, cc = 0)
      , buildVideoPesPacket(videoPid, pts = 93003L, cc = 1, sliceRow = Some(1)) ++ buildAdtsAudioPesPacket(audioPid, pts = 91920L, cc = 1)
      , buildVideoPesPacket(videoPid, pts = 120000L, cc = 2, isKeyframe = true) ++ buildAdtsAudioPesPacket(audioPid, pts = 120000L, cc = 2)
      , buildVideoPesPacket(videoPid, pts = 123003L, cc = 3, sliceRow = Some(1)) ++ buildAdtsAudioPesPacket(audioPid, pts = 121920L, cc = 3)
      , buildVideoPesPacket(videoPid, pts = 126006L, cc = 4, sliceRow = Some(1)) ++ buildAdtsAudioPesPacket(audioPid, pts = 123840L, cc = 4)
      , buildVideoPesPacket(videoPid, pts = 129009L, cc = 5, sliceRow = Some(1)) ++ buildAdtsAudioPesPacket(audioPid, pts = 125760L, cc = 5)
      )

      val emittedChunks = Source(rawChunks)
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = Duration.Zero
          , audioLossTimeout = Duration.Zero
          , recentGopBuffer = Some(gopBuffer)
          )
        )
        .runWith(Sink.seq)
        .futureValue

      val _ = emittedChunks.size shouldBe 6
      val replayAttachedBytes = new java.util.concurrent.atomic.AtomicLong(0L)
      val audioPrimedCount = new java.util.concurrent.atomic.AtomicInteger(0)

      // Client attaches at chunk #5 (index 4), mid-GOP #2
      val clientOut = MpegTsSync.primeClientSource(
        Source(emittedChunks.drop(4).toList)
      , cachedHeadersRef
      , gopBufferOpt = Some(gopBuffer)
      , primeAudioBeforeKeyframe = true
      , onAudioPrimed = () => { val _ = audioPrimedCount.incrementAndGet() }
      , onGopReplayAttach = bytes => replayAttachedBytes.set(bytes)
      ).runWith(Sink.fold(ByteString.empty)(_ ++ _)).futureValue

      val _ = replayAttachedBytes.get() should be > 0L
      val _ = audioPrimedCount.get() shouldBe 1

      val totalPkts = clientOut.length / 188
      val _ = (clientOut.length % 188) shouldBe 0
      val lastCcByPid = scala.collection.mutable.Map.empty[Int, Int]
      val videoPtsSeq = scala.collection.mutable.ArrayBuffer.empty[Long]
      val audioPtsSeq = scala.collection.mutable.ArrayBuffer.empty[Long]

      var idx = 0
      while (idx < totalPkts) {
        val pkt = clientOut.slice(idx * 188, (idx + 1) * 188).toArray
        val pid = ((pkt(1) & 0x1F) << 8) | (pkt(2) & 0xFF)
        val afc = (pkt(3) & 0x30) >> 4
        val cc = pkt(3) & 0x0F
        if (pid != MpegTsSync.NullPid) {
          val isDisc = (afc == 2 || afc == 3) && (pkt(4) & 0xFF) >= 1 && (pkt(5) & 0x80) != 0
          if (isDisc) {
            val _ = lastCcByPid.remove(pid)
          } else if (afc == 1 || afc == 3) {
            lastCcByPid.get(pid).foreach { prev =>
              val _ = cc shouldBe ((prev + 1) & 0x0F)
            }
            val _ = lastCcByPid.put(pid, cc)
          }
        }
        val pesOff = FreezeFramePacer.findPesHeaderOffset(pkt, 0)
        if (pesOff >= 0) {
          val pts = FreezeFramePacer.readPesPts(pkt, pesOff, 188)
          if (pts >= 0L) {
            if (pid == videoPid) videoPtsSeq += pts
            else if (pid == audioPid) audioPtsSeq += pts
          }
        }
        idx += 1
      }

      val _ = videoPtsSeq.toList shouldBe List(90000L, 93003L, 120000L, 123003L, 126006L, 129009L)
      val _ = audioPtsSeq.head should be < 90000L
      audioPtsSeq.tail.toList shouldBe List(90000L, 91920L, 120000L, 121920L, 123840L, 125760L)
    }

    "cacheFlow should inject 22-byte 0xB3+0xB5 sequence header before bare 0xB8 GOP packets once locked with monotonic CC" in {
      val videoPid = 0x0101
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacket(pmtPid = 0x0100, pcrPid = videoPid, videoPid = videoPid)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val injectedCount = new java.util.concurrent.atomic.AtomicInteger(0)

      val seq22 = Array[Byte](
        0x00.toByte, 0x00.toByte, 0x01.toByte, 0xB3.toByte,
        0x78.toByte, 0x04.toByte, 0x38.toByte, 0x12.toByte,
        0x34.toByte, 0x56.toByte, 0x78.toByte, 0x98.toByte,
        0x00.toByte, 0x00.toByte, 0x01.toByte, 0xB5.toByte,
        0x14.toByte, 0x82.toByte, 0x00.toByte, 0x01.toByte,
        0x00.toByte, 0x00.toByte
      )

      def makeSeq22Packet(pts: Long, cc: Int): ByteString = {
        val arr = buildVideoPesPacket(videoPid, pts = pts, cc = cc, isKeyframe = false).toArray
        System.arraycopy(seq22, 0, arr, 18, seq22.length)
        ByteString(arr)
      }

      val p1 = makeSeq22Packet(90000L, cc = 0)
      val p2 = makeSeq22Packet(120000L, cc = 1)
      val bareGop = withCc(buildKeyframePacket(videoPid, isH264 = false, isGop = true), cc = 2, pusi = true)

      val out = Source(List(pat, pmt, p1, p2, bareGop))
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = Duration.Zero
          , onSeqHeaderInjected = () => { val _ = injectedCount.incrementAndGet() }
          )
        )
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = injectedCount.get() shouldBe 1
      val _ = cachedHeadersRef.get().lockedSeqHeader.map(_.length) shouldBe Some(22)
      // PAT (1) + PMT (1) + p1 (1) + p2 (1) + injected 0xB3+0xB5 (1) + bareGop (1) = 6 packets
      val _ = out.length shouldBe (6 * 188)

      val injectedPkt = out.slice(4 * 188, 5 * 188).toArray
      val _ = (((injectedPkt(1) & 0x1F) << 8) | (injectedPkt(2) & 0xFF)) shouldBe videoPid
      val _ = FreezeFramePacer.hasMpeg2SequenceHeader(injectedPkt, 0, 188) shouldBe true
      val _ = FreezeFramePacer.parseMpeg2SequenceExtension(injectedPkt, 0, 188) shouldBe Some(ByteString.fromArray(seq22, 12, 10))

      val bareGopOut = out.slice(5 * 188, 6 * 188).toArray
      val _ = (injectedPkt(3) & 0x0F) shouldBe 2
      (bareGopOut(3) & 0x0F) shouldBe 3
    }

    "cacheFlow should not inject sequence header mid-PES or split GOP on PUSI=0 0xB8 continuation after PUSI=1 0xB3+quant+0xB5" in {
      val videoPid = 0x0101
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacket(pmtPid = 0x0100, pcrPid = videoPid, videoPid = videoPid)
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val gopBuffer = new RecentGopBuffer(maxGops = 1, maxBytes = 1024 * 1024, maxDurationTicks = 405000L)
      val injectedCount = new java.util.concurrent.atomic.AtomicInteger(0)

      val seq22 = Array[Byte](
        0x00.toByte, 0x00.toByte, 0x01.toByte, 0xB3.toByte,
        0x78.toByte, 0x04.toByte, 0x38.toByte, 0x12.toByte,
        0x34.toByte, 0x56.toByte, 0x78.toByte, 0x98.toByte,
        0x00.toByte, 0x00.toByte, 0x01.toByte, 0xB5.toByte,
        0x14.toByte, 0x82.toByte, 0x00.toByte, 0x01.toByte,
        0x00.toByte, 0x00.toByte
      )

      def makeSeq22Packet(pts: Long, cc: Int): ByteString = {
        val arr = buildVideoPesPacket(videoPid, pts = pts, cc = cc, isKeyframe = false).toArray
        System.arraycopy(seq22, 0, arr, 18, seq22.length)
        ByteString(arr)
      }

      val kfPkt1 = {
        val arr = buildVideoPesPacket(videoPid, pts = 150000L, cc = 2, isKeyframe = false).toArray
        arr(18) = 0x00.toByte
        arr(19) = 0x00.toByte
        arr(20) = 0x01.toByte
        arr(21) = 0xB3.toByte
        arr(22) = 0x78.toByte
        arr(23) = 0x04.toByte
        arr(24) = 0x38.toByte
        arr(25) = 0x12.toByte
        arr(26) = 0x34.toByte
        arr(27) = 0x56.toByte
        arr(28) = 0x78.toByte
        arr(29) = 0x9A.toByte
        var q = 0
        while (q < 64) {
          arr(30 + q) = 0x10.toByte
          q += 1
        }
        System.arraycopy(seq22, 12, arr, 94, 10)
        ByteString(arr)
      }

      val kfPkt2 = {
        val arr = Array.fill[Byte](188)(0xFF.toByte)
        arr(0) = 0x47.toByte
        arr(1) = ((videoPid >> 8) & 0x1F).toByte
        arr(2) = (videoPid & 0xFF).toByte
        arr(3) = 0x13.toByte
        arr(4) = 0x00.toByte
        arr(5) = 0x00.toByte
        arr(6) = 0x01.toByte
        arr(7) = 0xB8.toByte
        arr(8) = 0x00.toByte
        arr(9) = 0x08.toByte
        arr(10) = 0x00.toByte
        arr(11) = 0x00.toByte
        arr(12) = 0x00.toByte
        arr(13) = 0x00.toByte
        arr(14) = 0x01.toByte
        arr(15) = 0x00.toByte
        ByteString(arr)
      }

      val pFrame = buildVideoPesPacket(videoPid, pts = 153003L, cc = 4, isKeyframe = false, sliceRow = Some(1))

      val emittedChunks = Source(List(pat ++ pmt, makeSeq22Packet(90000L, cc = 0), makeSeq22Packet(120000L, cc = 1), kfPkt1, kfPkt2, pFrame))
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = Duration.Zero
          , audioLossTimeout = Duration.Zero
          , recentGopBuffer = Some(gopBuffer)
          , onSeqHeaderInjected = () => { val _ = injectedCount.incrementAndGet() }
          )
        )
        .runWith(Sink.seq)
        .futureValue

      val _ = injectedCount.get() shouldBe 0
      val _ = cachedHeadersRef.get().lockedSeqHeader.map(_.length) shouldBe Some(22)
      val _ = emittedChunks.size shouldBe 6

      val replay = gopBuffer.replayPrefixBefore(emittedChunks(5))
      val _ = replay.isDefined shouldBe true
      val slice = replay.get
      val _ = slice.gopCount shouldBe 1
      val _ = slice.bytes shouldBe (emittedChunks(3) ++ emittedChunks(4))
      (slice.bytes(1) & 0x40) should not be 0
    }

    "cacheFlow and RecentGopBuffer should treat H.264 multi-slice IDR across PUSI=1 and PUSI=0 chunks as a single GOP" in {
      val videoPid = 0x0101
      val audioPid = 0x0102
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(
        pmtPid = 0x0100
      , pcrPid = videoPid
      , videoPid = videoPid
      , videoStreamType = 0x1B
      , audioPid = audioPid
      , audioStreamType = 0x0F
      )
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](MpegTsSync.CachedHeaders())
      val gopBuffer = new RecentGopBuffer(maxGops = 2, maxBytes = 1024 * 1024, maxDurationTicks = 405000L)

      val chunk1 = {
        val arr = buildVideoPesPacket(videoPid, pts = 90000L, cc = 0, isKeyframe = false).toArray
        arr(18) = 0x00.toByte
        arr(19) = 0x00.toByte
        arr(20) = 0x00.toByte
        arr(21) = 0x01.toByte
        arr(22) = 0x67.toByte
        arr(23) = 0x42.toByte
        arr(24) = 0x00.toByte
        arr(25) = 0x1E.toByte
        arr(26) = 0x00.toByte
        arr(27) = 0x00.toByte
        arr(28) = 0x00.toByte
        arr(29) = 0x01.toByte
        arr(30) = 0x65.toByte
        arr(31) = 0x88.toByte
        arr(32) = 0x84.toByte
        ByteString(arr)
      }

      val chunk2 = {
        val arr = Array.fill[Byte](188)(0xFF.toByte)
        arr(0) = 0x47.toByte
        arr(1) = ((videoPid >> 8) & 0x1F).toByte
        arr(2) = (videoPid & 0xFF).toByte
        arr(3) = 0x11.toByte
        arr(4) = 0x00.toByte
        arr(5) = 0x00.toByte
        arr(6) = 0x00.toByte
        arr(7) = 0x01.toByte
        arr(8) = 0x65.toByte
        arr(9) = 0x88.toByte
        arr(10) = 0x84.toByte
        ByteString(arr)
      }

      val chunk3 = {
        val arr = buildVideoPesPacket(videoPid, pts = 93003L, cc = 2, isKeyframe = false).toArray
        arr(18) = 0x00.toByte
        arr(19) = 0x00.toByte
        arr(20) = 0x00.toByte
        arr(21) = 0x01.toByte
        arr(22) = 0x41.toByte
        arr(23) = 0x9A.toByte
        arr(24) = 0x22.toByte
        ByteString(arr)
      }

      val emittedChunks = Source(List(pat ++ pmt, chunk1, chunk2, chunk3))
        .via(
          MpegTsSync.cacheFlow(
            cachedHeadersRef
          , freezeThreshold = Duration.Zero
          , audioLossTimeout = Duration.Zero
          , recentGopBuffer = Some(gopBuffer)
          )
        )
        .runWith(Sink.seq)
        .futureValue

      val _ = emittedChunks.size shouldBe 4
      val replay = gopBuffer.replayPrefixBefore(emittedChunks(3))
      val _ = replay.isDefined shouldBe true
      val slice = replay.get
      val _ = slice.gopCount shouldBe 1
      val _ = slice.bytes shouldBe (emittedChunks(1) ++ emittedChunks(2))
      (slice.bytes(1) & 0x40) should not be 0
    }

    "primeClientSource and alignToIFrame should flush pre-audio hold on second PUSI=1 ADTS packet when first PUSI=1 packet has 0 ES bytes" in {
      val videoPid = 256
      val audioPid = 257
      val pat = buildPatPacket(0x0100)
      val pmt = buildFullPmtPacketWithAudio(
        pmtPid = 0x0100
      , pcrPid = videoPid
      , videoPid = videoPid
      , videoStreamType = 0x02
      , audioPid = audioPid
      , audioStreamType = 0x0F
      )
      val cachedHeadersRef = new AtomicReference[MpegTsSync.CachedHeaders](
        MpegTsSync.CachedHeaders(
          pat = Some(pat)
        , pmt = Some(pmt)
        , pcrPid = Some(videoPid)
        , videoPid = Some(videoPid)
        , videoStreamType = Some(0x02)
        , audioPids = Seq(audioPid)
        , audioStreamTypes = Map(audioPid -> 0x0F)
        )
      )

      val keyDts = 900000L
      val key = buildVideoPesPacket(videoPid, pts = 902970L, dtsOpt = Some(keyDts), cc = 0, isKeyframe = true)
      val v1 = buildVideoPesPacket(videoPid, pts = 905973L, cc = 1, sliceRow = Some(1))
      val v2 = buildVideoPesPacket(videoPid, pts = 908976L, cc = 2, sliceRow = Some(1))
      val audioStuffingOnly = {
        val arr = Array.fill[Byte](188)(0xFF.toByte)
        arr(0) = 0x47.toByte
        arr(1) = (0x40 | ((audioPid >> 8) & 0x1F)).toByte
        arr(2) = (audioPid & 0xFF).toByte
        arr(3) = 0x10.toByte
        arr(4) = 0x00.toByte
        arr(5) = 0x00.toByte
        arr(6) = 0x01.toByte
        arr(7) = 0xC0.toByte
        arr(8) = 0x00.toByte
        arr(9) = 0xB2.toByte
        arr(10) = 0x80.toByte
        arr(11) = 0x80.toByte
        arr(12) = 175.toByte // PES header + stuffing consumes all remaining 175 bytes (0 ES bytes)
        FreezeFramePacer.encodePtsBytes(arr, 13, 2, 903000L)
        ByteString(arr)
      }
      val audioAdts = buildAdtsAudioPesPacket(audioPid, pts = 904920L, cc = 1)

      val primedCold = new java.util.concurrent.atomic.AtomicInteger(0)
      val coldProbe = MpegTsSync.primeClientSource(
        Source(List(key, v1, v2, audioStuffingOnly, audioAdts)).concat(Source.never)
      , cachedHeadersRef
      , primeAudioBeforeKeyframe = true
      , preAudioMaxPackets = 4096
      , onAudioPrimed = () => { val _ = primedCold.incrementAndGet() }
      ).runWith(org.apache.pekko.stream.testkit.scaladsl.TestSink[ByteString]())

      val _ = coldProbe.request(10)
      val firstChunk = coldProbe.expectNext(1.second)
      val flushedChunk = coldProbe.expectNext(1.second)
      val _ = coldProbe.cancel()

      val _ = primedCold.get() shouldBe 1
      val _ = firstChunk shouldBe cachedHeadersRef.get().syncPrefix
      val firstFlushedPid = ((flushedChunk(1) & 0x1F) << 8) | (flushedChunk(2) & 0xFF)
      val _ = firstFlushedPid shouldBe audioPid

      val primedAlign = new java.util.concurrent.atomic.AtomicInteger(0)
      val alignProbe = Source(List(key, v1, v2, audioStuffingOnly, audioAdts))
        .concat(Source.never)
        .via(
          MpegTsSync.alignToIFrame(
            videoPid = Some(videoPid)
          , videoStreamType = Some(0x02)
          , audioPids = Seq(audioPid)
          , audioStreamTypes = Map.empty
          , primeAudioBeforeKeyframe = true
          , preAudioMaxPackets = 4096
          , onAudioPrimed = () => { val _ = primedAlign.incrementAndGet() }
          )
        )
        .runWith(org.apache.pekko.stream.testkit.scaladsl.TestSink[ByteString]())

      val _ = alignProbe.request(10)
      val alignEmitted = alignProbe.expectNext(1.second)
      val _ = alignProbe.cancel()

      val _ = primedAlign.get() shouldBe 1
      val alignFirstPid = ((alignEmitted(1) & 0x1F) << 8) | (alignEmitted(2) & 0xFF)
      val _ = alignFirstPid shouldBe audioPid
      alignEmitted.length shouldBe (6 * 188)
    }

    "alignToIFrame should not hold video packets when primary audio stream type is unsupported (MPEG-1 Layer II 0x03)" in {
      val videoPid = 256
      val audioPid = 257
      val key = buildVideoPesPacket(videoPid, pts = 902970L, dtsOpt = Some(900000L), cc = 0, isKeyframe = true)
      val p1 = buildVideoPesPacket(videoPid, pts = 905973L, cc = 1, sliceRow = Some(1))
      val p2 = buildVideoPesPacket(videoPid, pts = 908976L, cc = 2, sliceRow = Some(1))
      val primedCount = new java.util.concurrent.atomic.AtomicInteger(0)

      val probe = Source(List(key, p1, p2))
        .concat(Source.never)
        .via(
          MpegTsSync.alignToIFrame(
            videoPid = Some(videoPid)
          , videoStreamType = Some(0x02)
          , audioPids = Seq(audioPid)
          , audioStreamTypes = Map(audioPid -> 0x03)
          , primeAudioBeforeKeyframe = true
          , preAudioMaxPackets = 4096
          , onAudioPrimed = () => { val _ = primedCount.incrementAndGet() }
          )
        )
        .runWith(org.apache.pekko.stream.testkit.scaladsl.TestSink[ByteString]())

      val _ = probe.request(3)
      val emitted = probe.expectNext(1.second) ++ probe.expectNext(1.second) ++ probe.expectNext(1.second)
      val _ = probe.cancel()

      val _ = primedCount.get() shouldBe 0
      emitted shouldBe (key ++ p1 ++ p2)
    }

    "normalizeClientCcFlow should continue normalizing TS CCs after leading non-TS bytes and rewrite afc=3 discontinuity CC to 0 then 1" in {
      val pid = 0x0101
      val garbage = ByteString(Array.fill[Byte](200)(0xAA.toByte))
      val p0 = buildMediaPacket(pid, cc = 5)
      val p1 = buildMediaPacket(pid, cc = 5)
      val p2 = buildMediaPacket(pid, cc = 5)
      val discAfc3 = {
        val arr = Array.fill[Byte](188)(0xFF.toByte)
        arr(0) = 0x47.toByte
        arr(1) = ((pid >> 8) & 0x1F).toByte
        arr(2) = (pid & 0xFF).toByte
        arr(3) = (0x30 | 9).toByte
        arr(4) = 1.toByte
        arr(5) = 0x80.toByte
        ByteString(arr)
      }
      val afterDisc = buildMediaPacket(pid, cc = 12)

      val out = Source(List(garbage, p0 ++ p1 ++ p2, discAfc3 ++ afterDisc))
        .via(MpegTsSync.normalizeClientCcFlow)
        .runWith(Sink.fold(ByteString.empty)(_ ++ _))
        .futureValue

      val _ = out.length shouldBe (200 + 5 * 188)
      val _ = out.take(200) shouldBe garbage
      val tsBytes = out.drop(200)
      val ccs = (0 until 5).map(i => tsBytes(i * 188 + 3) & 0x0F)
      ccs shouldBe Seq(0, 1, 2, 0, 1)
    }
  }
}
