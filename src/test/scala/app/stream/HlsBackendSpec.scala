package app.stream

import org.junit.runner.RunWith
import org.scalatest.concurrent.{Eventually, ScalaFutures}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

import scala.concurrent.duration._

@RunWith(classOf[JUnitRunner])
class HlsBackendSpec extends AnyFlatSpec with Matchers with ScalaFutures with Eventually {
  override given patienceConfig: PatienceConfig = PatienceConfig(timeout = 5.seconds)

  "HlsBackend" should "have name hls" in {
    HlsBackend.name shouldBe "hls"
  }

  it should "implement StreamBackend" in {
    HlsBackend.isInstanceOf[StreamBackend] shouldBe true
  }

  "M3U8.resolveSegmentUri" should "build absolute segment URL from relative and base" in {
    val base = "http://host/dir/playlist.m3u8"
    val rel = "seg0.ts"
    val resolved = M3U8.resolveSegmentUri(rel, base)
    resolved shouldBe "http://host/dir/seg0.ts"
  }

  "M3U8.Playlist" should "expose targetDuration for polling interval" in {
    val p = M3U8.Playlist(targetDuration = 6, mediaSequence = 0, segments = Seq.empty, isEndList = false)
    p.targetDuration shouldBe 6
  }

  "HlsBackend.HlsError" should "include recovery error types" in {
    val _ = HlsBackend.HlsError.SessionEnded shouldBe a[HlsBackend.HlsError]
    val _ = HlsBackend.HlsError.PollExhausted shouldBe a[HlsBackend.HlsError]
    val _ = HlsBackend.HlsError.SegmentNotReady shouldBe a[HlsBackend.HlsError]
    val _ = HlsBackend.HlsError.SegmentRangeMismatch("x") shouldBe a[HlsBackend.HlsError]
    HlsBackend.HlsError.Unauthorized(org.apache.pekko.http.scaladsl.model.StatusCodes.Unauthorized) shouldBe a[HlsBackend.HlsError]
  }

  "HlsBackend.pollOutcomeToFuture" should "propagate SessionEnded as failure" in {
    val state = HlsPlaylistPoller.initial("http://host/pl.m3u8")
    val playlist = M3U8.Playlist(
      targetDuration = 6
    , mediaSequence = 0
    , segments = Seq(M3U8.Segment("a.ts", 6.0, None, None))
    , isEndList = true
    )
    val outcome = HlsPlaylistPoller.onPlaylist(state, playlist, defaultPollSec = 2)
    val failed = HlsBackend.pollOutcomeToFuture(outcome).failed.futureValue
    failed shouldBe HlsBackend.HlsError.SessionEnded
  }

  it should "propagate PollExhausted as failure" in {
    val state = HlsPlaylistPoller.PollState("http://host/pl.m3u8", 0, 0, 0, 1, false)
    val outcome = HlsPlaylistPoller.onFetchError(state, maxFetchFailures = 2)
    val failed = HlsBackend.pollOutcomeToFuture(outcome).failed.futureValue
    failed shouldBe HlsBackend.HlsError.PollExhausted
  }

  it should "propagate SessionEnded when stall probe reports session closed" in {
    import scala.concurrent.ExecutionContext.Implicits.global
    import scala.concurrent.Future
    val state = HlsPlaylistPoller.initial("http://host/pl.m3u8", lastSeq = 10).copy(stallPolls = HlsPlaylistPoller.sessionProbeMinPolls - 1)
    val rawOutcome = HlsPlaylistPoller.onPlaylistNotModified(state)
    val failed = HlsPlaylistPoller
      .resolveStallOutcome(rawOutcome, () => Future.successful(false))
      .flatMap(HlsBackend.pollOutcomeToFuture)
      .failed
      .futureValue
    failed shouldBe HlsBackend.HlsError.SessionEnded
  }

  it should "pace segment 3 at the live edge without inflating fetchMs" in {
    import app.AppContext
    import app.config.AppConfig
    import app.metrics.ServiceMetrics
    import app.tuner.TabloLegacy.Response.Discover
    import org.apache.pekko.actor.typed.ActorSystem
    import org.apache.pekko.actor.typed.scaladsl.Behaviors
    import org.apache.pekko.http.scaladsl.Http
    import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, StatusCodes}
    import org.apache.pekko.http.scaladsl.server.Directives._
    import org.apache.pekko.stream.KillSwitches
    import org.apache.pekko.stream.scaladsl.{Keep, Sink}
    import org.apache.pekko.util.ByteString
    import scala.concurrent.{Await, Promise}

    val config = AppConfig.load(Map.empty).config
    val discover = Discover(
      friendlyName = "Tablo Legacy Gen Proxy"
    , localIp = config.proxy.ip
    , protocol = config.tablo.protocol
    , port = config.proxy.port
    )
    AppContext.initialize(config, discover)

    given system: ActorSystem[Any] = ActorSystem(Behaviors.empty[Any], "hls-backend-pacer-spec")

    val tsPayload = {
      val builder = ByteString.newBuilder
      var i = 0
      while (i < 20) {
        val pkt = Array.fill[Byte](HlsSegmentPacer.PacketSize)((i & 0xFF).toByte)
        pkt(0) = 0x47.toByte
        pkt(1) = 0x01.toByte
        pkt(2) = 0x00.toByte
        pkt(3) = (0x10 | (i & 0x0F)).toByte
        val _ = builder.putBytes(pkt)
        i += 1
      }
      builder.result()
    }

    val playlistBody =
      """#EXTM3U
        |#EXT-X-VERSION:3
        |#EXT-X-TARGETDURATION:1
        |#EXT-X-MEDIA-SEQUENCE:1
        |#EXTINF:0.45,
        |seg1.ts
        |#EXTINF:0.45,
        |seg2.ts
        |#EXTINF:0.45,
        |seg3.ts
        |""".stripMargin

    val route = concat(
      path("pl.m3u8") {
        get {
          complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, playlistBody))
        }
      }
    , path(Segment) { segName =>
        get {
          if (segName.startsWith("seg") && segName.endsWith(".ts")) {
            complete(HttpEntity(ContentTypes.`application/octet-stream`, tsPayload))
          } else {
            complete(StatusCodes.NotFound)
          }
        }
      }
    )

    val binding = Await.result(Http(system.classicSystem).newServerAt("127.0.0.1", 0).bind(route), 5.seconds)
    try {
      val port = binding.localAddress.getPort
      val serviceMetrics = new ServiceMetrics()
      val collector = new StreamMetrics.HlsCollector(Some(serviceMetrics))
      val seg3Completed = Promise[Unit]()

      val startNs = System.nanoTime()
      val (killSwitch, streamFuture) = HlsBackend
        .stream(
          playlistUrl = s"http://127.0.0.1:$port/pl.m3u8"
        , label = "test-pacer"
        , liveEdgeCount = 3
        , metricsCollector = Some(collector)
        , onSeqAdvanced = seq => {
            if (seq >= 4) {
              val _ = seg3Completed.trySuccess(())
            }
          }
        )
        .viaMat(KillSwitches.single)(Keep.right)
        .toMat(Sink.fold(ByteString.empty)(_ ++ _))(Keep.both)
        .run()

      Await.result(seg3Completed.future, 5.seconds)
      val elapsedMs = (System.nanoTime() - startNs) / 1000000L
      killSwitch.shutdown()

      val received = streamFuture.futureValue
      val _ = received shouldBe (tsPayload ++ tsPayload ++ tsPayload)
      val _ = elapsedMs should be >= 250L
      val _ = serviceMetrics.hlsSegsPaced.value shouldBe 1L
      val stats = eventually(timeout(2.seconds), interval(25.millis)) {
        val current = collector.currentWindowStats()
        val _ = current.segs shouldBe 3L
        current
      }
      stats.segFetchMaxMs should be < 200L
    } finally {
      val _ = Await.result(binding.terminate(2.seconds), 5.seconds)
      system.terminate()
      val _ = Await.result(system.whenTerminated, 5.seconds)
    }
  }
}
