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
    val _ = HlsBackend.HlsError.PlaylistTimeout(8000L) shouldBe a[HlsBackend.HlsError]
    val _ = HlsBackend.HlsError.SegmentTimeout(12000L) shouldBe a[HlsBackend.HlsError]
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
      stats.segFetchMaxMs should be < 500L
    } finally {
      val _ = Await.result(binding.terminate(2.seconds), 5.seconds)
      system.terminate()
      val _ = Await.result(system.whenTerminated, 5.seconds)
    }
  }

  "HlsBackend.executeWithTimeout" should "fail with PlaylistTimeout and discard late response bytes" in {
    import org.apache.pekko.actor.typed.ActorSystem
    import org.apache.pekko.actor.typed.scaladsl.Behaviors
    import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse}
    import org.apache.pekko.stream.scaladsl.Source
    import org.apache.pekko.util.ByteString
    import scala.concurrent.{Await, Promise}

    given system: ActorSystem[Any] = ActorSystem(Behaviors.empty[Any], "hls-backend-timeout-unit-spec")
    given scala.concurrent.ExecutionContext = system.executionContext
    given org.apache.pekko.stream.Materializer = org.apache.pekko.stream.SystemMaterializer(system).materializer

    try {
      val lateResponsePromise = Promise[HttpResponse]()
      val entityDrained = Promise[Unit]()
      val trackedSource = Source
        .single(ByteString("late-playlist"))
        .watchTermination { (_, done) =>
          done.onComplete { _ =>
            val _ = entityDrained.trySuccess(())
          }
        }

      val resultFuture = HlsBackend.executeWithTimeout(
        lateResponsePromise.future
      , timeout = 120.millis
      , scheduler = system.classicSystem.scheduler
      ) { (resp, remaining) =>
        resp.entity.toStrict(remaining).map(_.data.utf8String)
      }

      val failure = resultFuture.failed.futureValue
      val _ = failure shouldBe HlsBackend.HlsError.PlaylistTimeout(120L)

      val _ = lateResponsePromise.success(
        HttpResponse(entity = HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, trackedSource))
      )
      Await.result(entityDrained.future, 2.seconds)
      entityDrained.isCompleted shouldBe true
    } finally {
      system.terminate()
      val _ = Await.result(system.whenTerminated, 5.seconds)
    }
  }

  it should "short-circuit immediately with SessionEnded when isClosed is true" in {
    import org.apache.pekko.actor.typed.ActorSystem
    import org.apache.pekko.actor.typed.scaladsl.Behaviors
    import scala.concurrent.{Await, Future}

    given system: ActorSystem[Any] = ActorSystem(Behaviors.empty[Any], "hls-backend-timeout-closed-spec")
    given scala.concurrent.ExecutionContext = system.executionContext
    given org.apache.pekko.stream.Materializer = org.apache.pekko.stream.SystemMaterializer(system).materializer

    try {
      var requestEvaluated = false
      val resultFuture = HlsBackend.executeWithTimeout(
        {
          requestEvaluated = true
          Future.failed(new RuntimeException("requestFuture should not be evaluated when closed"))
        }
      , timeout = 5.seconds
      , scheduler = system.classicSystem.scheduler
      , isClosed = () => true
      ) { (resp, remaining) =>
        resp.entity.toStrict(remaining).map(_.data.utf8String)
      }

      val failure = resultFuture.failed.futureValue
      val _ = failure shouldBe HlsBackend.HlsError.SessionEnded
      requestEvaluated shouldBe false
    } finally {
      system.terminate()
      val _ = Await.result(system.whenTerminated, 5.seconds)
    }
  }

  it should "fail with PlaylistTimeout when 200 OK headers are followed by a stalled chunked body" in {
    import org.apache.pekko.actor.typed.ActorSystem
    import org.apache.pekko.actor.typed.scaladsl.Behaviors
    import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
    import org.apache.pekko.stream.scaladsl.Source
    import org.apache.pekko.util.ByteString
    import scala.concurrent.{Await, Future}

    given system: ActorSystem[Any] = ActorSystem(Behaviors.empty[Any], "hls-backend-timeout-stalled-body-spec")
    given scala.concurrent.ExecutionContext = system.executionContext
    given org.apache.pekko.stream.Materializer = org.apache.pekko.stream.SystemMaterializer(system).materializer

    try {
      val stalledResponse = HttpResponse(
        status = StatusCodes.OK
      , entity = HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source.never[ByteString])
      )
      val resultFuture = HlsBackend.executeWithTimeout(
        Future.successful(stalledResponse)
      , timeout = 120.millis
      , scheduler = system.classicSystem.scheduler
      ) { (resp, remaining) =>
        resp.entity.toStrict(remaining).map(_.data.utf8String)
      }

      val failure = resultFuture.failed.futureValue
      failure shouldBe HlsBackend.HlsError.PlaylistTimeout(120L)
    } finally {
      system.terminate()
      val _ = Await.result(system.whenTerminated, 5.seconds)
    }
  }

  "HlsBackend.stream" should "time out a hung playlist poll and recover on retry" in {
    import app.AppContext
    import app.config.AppConfig
    import app.tuner.TabloLegacy.Response.Discover
    import java.util.concurrent.atomic.AtomicInteger
    import org.apache.pekko.actor.typed.ActorSystem
    import org.apache.pekko.actor.typed.scaladsl.Behaviors
    import org.apache.pekko.http.scaladsl.Http
    import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
    import org.apache.pekko.http.scaladsl.server.Directives._
    import org.apache.pekko.stream.KillSwitches
    import org.apache.pekko.stream.scaladsl.{Keep, Sink}
    import org.apache.pekko.util.ByteString
    import scala.concurrent.{Await, Promise}

    val config = AppConfig.load(Map(
      "STREAM_HLS_PLAYLIST_TIMEOUT_SEC" -> "1",
      "STREAM_HLS_POLL_FAILURES_MAX" -> "4",
      "STREAM_HLS_PACE_SEGMENTS" -> "false"
    )).config
    val discover = Discover(
      friendlyName = "Tablo Legacy Gen Proxy"
    , localIp = config.proxy.ip
    , protocol = config.tablo.protocol
    , port = config.proxy.port
    )
    AppContext.initialize(config, discover)

    given system: ActorSystem[Any] = ActorSystem(Behaviors.empty[Any], "hls-backend-timeout-retry-spec")

    val tsPayload = {
      val pkt = Array.fill[Byte](HlsSegmentPacer.PacketSize)(0x11.toByte)
      pkt(0) = 0x47.toByte
      pkt(1) = 0x01.toByte
      pkt(2) = 0x00.toByte
      pkt(3) = 0x10.toByte
      ByteString(pkt)
    }

    val playlist1 =
      """#EXTM3U
        |#EXT-X-VERSION:3
        |#EXT-X-TARGETDURATION:1
        |#EXT-X-MEDIA-SEQUENCE:1
        |#EXTINF:0.5,
        |seg1.ts
        |""".stripMargin

    val playlist2 =
      """#EXTM3U
        |#EXT-X-VERSION:3
        |#EXT-X-TARGETDURATION:1
        |#EXT-X-MEDIA-SEQUENCE:2
        |#EXTINF:0.5,
        |seg2.ts
        |""".stripMargin

    val plHits = new AtomicInteger(0)
    val hungPollPromise = Promise[HttpResponse]()

    val route = concat(
      path("pl.m3u8") {
        get {
          val n = plHits.incrementAndGet()
          if (n <= 2) {
            // Hit 1: resolveMediaPlaylistUrl; Hit 2: initial unfoldAsync poll -> emit seg1
            complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, playlist1))
          } else if (n == 3) {
            // Hit 3: simulate hung Tablo :80 TCP socket until timed out
            complete(hungPollPromise.future)
          } else {
            // Hit 4+: recovered playlist advancing to seg2
            complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, playlist2))
          }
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
      val seg2Received = Promise[Unit]()

      val (killSwitch, streamFuture) = HlsBackend
        .stream(
          playlistUrl = s"http://127.0.0.1:$port/pl.m3u8"
        , label = "test-timeout-retry"
        , liveEdgeCount = 1
        , onSeqAdvanced = seq => {
            if (seq >= 3) {
              val _ = seg2Received.trySuccess(())
            }
          }
        )
        .viaMat(KillSwitches.single)(Keep.right)
        .toMat(Sink.fold(ByteString.empty)(_ ++ _))(Keep.both)
        .run()

      Await.result(seg2Received.future, 6.seconds)
      killSwitch.shutdown()
      val _ = hungPollPromise.trySuccess(HttpResponse(entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, playlist2)))

      val received = streamFuture.futureValue
      val _ = received shouldBe (tsPayload ++ tsPayload)
      plHits.get() should be >= 4
    } finally {
      val _ = hungPollPromise.trySuccess(HttpResponse(StatusCodes.ServiceUnavailable))
      val _ = Await.result(binding.terminate(2.seconds), 5.seconds)
      system.terminate()
      val _ = Await.result(system.whenTerminated, 5.seconds)
    }
  }

  it should "suppress post-teardown poll metrics and session probes when an in-flight playlist fetch completes late" in {
    import app.AppContext
    import app.config.AppConfig
    import app.metrics.ServiceMetrics
    import app.tuner.TabloLegacy.Response.Discover
    import java.util.concurrent.atomic.AtomicInteger
    import org.apache.pekko.actor.typed.ActorSystem
    import org.apache.pekko.actor.typed.scaladsl.Behaviors
    import org.apache.pekko.http.scaladsl.Http
    import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
    import org.apache.pekko.http.scaladsl.server.Directives._
    import org.apache.pekko.stream.KillSwitches
    import org.apache.pekko.stream.scaladsl.{Keep, Sink}
    import org.apache.pekko.util.ByteString
    import scala.concurrent.{Await, Future, Promise}

    val config = AppConfig.load(Map(
      "STREAM_HLS_PLAYLIST_TIMEOUT_SEC" -> "1",
      "STREAM_HLS_POLL_FAILURES_MAX" -> "2",
      "STREAM_HLS_PACE_SEGMENTS" -> "false"
    )).config
    val discover = Discover(
      friendlyName = "Tablo Legacy Gen Proxy"
    , localIp = config.proxy.ip
    , protocol = config.tablo.protocol
    , port = config.proxy.port
    )
    AppContext.initialize(config, discover)

    given system: ActorSystem[Any] = ActorSystem(Behaviors.empty[Any], "hls-backend-teardown-guard-spec")

    val tsPayload = {
      val pkt = Array.fill[Byte](HlsSegmentPacer.PacketSize)(0x22.toByte)
      pkt(0) = 0x47.toByte
      pkt(1) = 0x01.toByte
      pkt(2) = 0x00.toByte
      pkt(3) = 0x10.toByte
      ByteString(pkt)
    }

    val playlist1 =
      """#EXTM3U
        |#EXT-X-VERSION:3
        |#EXT-X-TARGETDURATION:1
        |#EXT-X-MEDIA-SEQUENCE:1
        |#EXTINF:0.3,
        |seg1.ts
        |""".stripMargin

    val plHits = new AtomicInteger(0)
    val inFlightPollStarted = Promise[Unit]()
    val heldPollResponse = Promise[HttpResponse]()
    val lateResponseDiscarded = Promise[Unit]()
    val aliveProbes = new AtomicInteger(0)

    val route = concat(
      path("pl.m3u8") {
        get {
          val n = plHits.incrementAndGet()
          if (n <= 2) {
            complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, playlist1))
          } else {
            val _ = inFlightPollStarted.trySuccess(())
            complete(heldPollResponse.future)
          }
        }
      }
    , path("seg1.ts") {
        get {
          complete(HttpEntity(ContentTypes.`application/octet-stream`, tsPayload))
        }
      }
    )

    val binding = Await.result(Http(system.classicSystem).newServerAt("127.0.0.1", 0).bind(route), 5.seconds)
    try {
      val port = binding.localAddress.getPort
      val serviceMetrics = new ServiceMetrics()
      val collector = new StreamMetrics.HlsCollector(Some(serviceMetrics))

      val (killSwitch, streamFuture) = HlsBackend
        .stream(
          playlistUrl = s"http://127.0.0.1:$port/pl.m3u8"
        , label = "test-teardown-guard"
        , liveEdgeCount = 1
        , checkSessionAlive = () => {
            val _ = aliveProbes.incrementAndGet()
            Future.successful(true)
          }
        , metricsCollector = Some(collector)
        )
        .viaMat(KillSwitches.single)(Keep.right)
        .toMat(Sink.fold(ByteString.empty)(_ ++ _))(Keep.both)
        .run()

      // Wait until poll #3 is actively in flight on the server, then tear down the stream
      Await.result(inFlightPollStarted.future, 5.seconds)
      killSwitch.shutdown()
      val _ = streamFuture.futureValue

      val _ = serviceMetrics.registry.stats(reset = true)
      // Complete the late in-flight response with 404 (which would normally trigger checkSessionAlive & poll metrics)
      val lateBody = org.apache.pekko.stream.scaladsl.Source
        .single(ByteString("late-404"))
        .watchTermination { (_, done) =>
          done.onComplete { _ =>
            val _ = lateResponseDiscarded.trySuccess(())
          }(using system.executionContext)
        }
      val _ = heldPollResponse.trySuccess(
        HttpResponse(
          status = StatusCodes.NotFound
        , entity = HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, lateBody)
        )
      )
      Await.result(lateResponseDiscarded.future, 2.seconds)
      Await.result(Future { () }(using system.executionContext), 2.seconds)

      val _ = serviceMetrics.hlsPollMs.isEmpty shouldBe true
      aliveProbes.get() shouldBe 0
    } finally {
      val _ = heldPollResponse.trySuccess(HttpResponse(StatusCodes.NotFound))
      val _ = Await.result(binding.terminate(2.seconds), 5.seconds)
      system.terminate()
      val _ = Await.result(system.whenTerminated, 5.seconds)
    }
  }

  it should "time out a hung segment fetch and recover on retry" in {
    import app.AppContext
    import app.config.AppConfig
    import app.metrics.ServiceMetrics
    import app.tuner.TabloLegacy.Response.Discover
    import java.util.concurrent.atomic.AtomicInteger
    import org.apache.pekko.actor.typed.ActorSystem
    import org.apache.pekko.actor.typed.scaladsl.Behaviors
    import org.apache.pekko.http.scaladsl.Http
    import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
    import org.apache.pekko.http.scaladsl.server.Directives._
    import org.apache.pekko.stream.KillSwitches
    import org.apache.pekko.stream.scaladsl.{Keep, Sink}
    import org.apache.pekko.util.ByteString
    import scala.concurrent.{Await, Promise}

    val config = AppConfig.load(Map(
      "STREAM_HLS_SEGMENT_TIMEOUT_SEC" -> "2",
      "STREAM_HLS_PACE_SEGMENTS" -> "false"
    )).config
    val discover = Discover(
      friendlyName = "Tablo Legacy Gen Proxy"
    , localIp = config.proxy.ip
    , protocol = config.tablo.protocol
    , port = config.proxy.port
    )
    AppContext.initialize(config, discover)

    given system: ActorSystem[Any] = ActorSystem(Behaviors.empty[Any], "hls-backend-segment-timeout-retry-spec")

    val tsPayload = {
      val pkt = Array.fill[Byte](HlsSegmentPacer.PacketSize)(0x33.toByte)
      pkt(0) = 0x47.toByte
      pkt(1) = 0x01.toByte
      pkt(2) = 0x00.toByte
      pkt(3) = 0x10.toByte
      ByteString(pkt)
    }

    val playlistBody =
      """#EXTM3U
        |#EXT-X-VERSION:3
        |#EXT-X-TARGETDURATION:1
        |#EXT-X-MEDIA-SEQUENCE:1
        |#EXTINF:0.5,
        |seg1.ts
        |""".stripMargin

    val segHits = new AtomicInteger(0)
    val hungSegPromise = Promise[HttpResponse]()

    val route = concat(
      path("pl.m3u8") {
        get {
          complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, playlistBody))
        }
      }
    , path("seg1.ts") {
        get {
          if (segHits.incrementAndGet() == 1) {
            complete(hungSegPromise.future)
          } else {
            complete(HttpEntity(ContentTypes.`application/octet-stream`, tsPayload))
          }
        }
      }
    )

    val binding = Await.result(Http(system.classicSystem).newServerAt("127.0.0.1", 0).bind(route), 5.seconds)
    try {
      val port = binding.localAddress.getPort
      val serviceMetrics = new ServiceMetrics()
      val collector = new StreamMetrics.HlsCollector(Some(serviceMetrics))
      val seg1Done = Promise[Unit]()

      val (killSwitch, streamFuture) = HlsBackend
        .stream(
          playlistUrl = s"http://127.0.0.1:$port/pl.m3u8"
        , label = "test-segment-timeout-retry"
        , liveEdgeCount = 1
        , metricsCollector = Some(collector)
        , onSeqAdvanced = seq => {
            if (seq >= 2) {
              val _ = seg1Done.trySuccess(())
            }
          }
        )
        .viaMat(KillSwitches.single)(Keep.right)
        .toMat(Sink.fold(ByteString.empty)(_ ++ _))(Keep.both)
        .run()

      Await.result(seg1Done.future, 8.seconds)
      killSwitch.shutdown()
      val _ = hungSegPromise.trySuccess(HttpResponse(StatusCodes.ServiceUnavailable))

      val received = streamFuture.futureValue
      val _ = received shouldBe tsPayload
      val _ = segHits.get() shouldBe 2
      serviceMetrics.hlsSegsRetries.value shouldBe 1L
    } finally {
      val _ = hungSegPromise.trySuccess(HttpResponse(StatusCodes.ServiceUnavailable))
      val _ = Await.result(binding.terminate(2.seconds), 5.seconds)
      system.terminate()
      val _ = Await.result(system.whenTerminated, 5.seconds)
    }
  }

  it should "not record short reads or advance sequence when cancelled mid-pacing of a ByteRange segment" in {
    import app.AppContext
    import app.config.AppConfig
    import app.metrics.ServiceMetrics
    import app.tuner.TabloLegacy.Response.Discover
    import java.util.concurrent.atomic.AtomicInteger
    import org.apache.pekko.actor.typed.ActorSystem
    import org.apache.pekko.actor.typed.scaladsl.Behaviors
    import org.apache.pekko.http.scaladsl.Http
    import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
    import org.apache.pekko.http.scaladsl.model.headers.RawHeader
    import org.apache.pekko.http.scaladsl.server.Directives._
    import org.apache.pekko.stream.KillSwitches
    import org.apache.pekko.stream.scaladsl.{Keep, Sink}
    import org.apache.pekko.util.ByteString
    import scala.concurrent.{Await, Promise}

    val config = AppConfig.load(Map(
      "STREAM_HLS_PACE_SEGMENTS" -> "true",
      "STREAM_HLS_PACE_RATIO" -> "0.9",
      "STREAM_HLS_PACE_TICK_MS" -> "25",
      "STREAM_HLS_INITIAL_BURST_SEGMENTS" -> "0"
    )).config
    val discover = Discover(
      friendlyName = "Tablo Legacy Gen Proxy"
    , localIp = config.proxy.ip
    , protocol = config.tablo.protocol
    , port = config.proxy.port
    )
    AppContext.initialize(config, discover)

    given system: ActorSystem[Any] = ActorSystem(Behaviors.empty[Any], "hls-backend-cancel-mid-pacing-spec")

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
    val segLen = tsPayload.size

    val playlistBody =
      s"""#EXTM3U
         |#EXT-X-VERSION:4
         |#EXT-X-TARGETDURATION:2
         |#EXT-X-MEDIA-SEQUENCE:1
         |#EXTINF:2.0,
         |#EXT-X-BYTERANGE:$segLen@0
         |seg1.ts
         |""".stripMargin

    val route = concat(
      path("pl.m3u8") {
        get {
          complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, playlistBody))
        }
      }
    , path("seg1.ts") {
        get {
          complete(
            HttpResponse(
              status = StatusCodes.PartialContent
            , headers = Seq(RawHeader("Content-Range", s"bytes 0-${segLen - 1}/$segLen"))
            , entity = HttpEntity(ContentTypes.`application/octet-stream`, tsPayload)
            )
          )
        }
      }
    )

    val binding = Await.result(Http(system.classicSystem).newServerAt("127.0.0.1", 0).bind(route), 5.seconds)
    try {
      val port = binding.localAddress.getPort
      val serviceMetrics = new ServiceMetrics()
      val collector = new StreamMetrics.HlsCollector(Some(serviceMetrics))
      val firstChunkSeen = Promise[Unit]()
      val seqAdvancedCount = new AtomicInteger(0)

      val (killSwitch, streamFuture) = HlsBackend
        .stream(
          playlistUrl = s"http://127.0.0.1:$port/pl.m3u8"
        , label = "test-cancel-mid-pacing"
        , liveEdgeCount = 1
        , metricsCollector = Some(collector)
        , onSeqAdvanced = _ => {
            val _ = seqAdvancedCount.incrementAndGet()
          }
        )
        .viaMat(KillSwitches.single)(Keep.right)
        .map { chunk =>
          if (chunk.nonEmpty) {
            val _ = firstChunkSeen.trySuccess(())
          }
          chunk
        }
        .toMat(Sink.fold(ByteString.empty)(_ ++ _))(Keep.both)
        .run()

      Await.result(firstChunkSeen.future, 5.seconds)
      killSwitch.shutdown()

      val received = streamFuture.futureValue
      val _ = received.nonEmpty shouldBe true
      val _ = received.size should be < segLen
      val _ = serviceMetrics.hlsSegsShortReads.value shouldBe 0L
      seqAdvancedCount.get() shouldBe 0
    } finally {
      val _ = Await.result(binding.terminate(2.seconds), 5.seconds)
      system.terminate()
      val _ = Await.result(system.whenTerminated, 5.seconds)
    }
  }

  it should "deliver complete bytes independently when the same Source is materialized twice" in {
    import app.AppContext
    import app.config.AppConfig
    import app.tuner.TabloLegacy.Response.Discover
    import java.util.concurrent.atomic.AtomicReference
    import org.apache.pekko.actor.typed.ActorSystem
    import org.apache.pekko.actor.typed.scaladsl.Behaviors
    import org.apache.pekko.http.scaladsl.Http
    import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity}
    import org.apache.pekko.http.scaladsl.server.Directives._
    import org.apache.pekko.stream.KillSwitches
    import org.apache.pekko.stream.scaladsl.{Keep, Sink}
    import org.apache.pekko.util.ByteString
    import scala.concurrent.{Await, Promise}

    val config = AppConfig.load(Map(
      "STREAM_HLS_PACE_SEGMENTS" -> "false"
    )).config
    val discover = Discover(
      friendlyName = "Tablo Legacy Gen Proxy"
    , localIp = config.proxy.ip
    , protocol = config.tablo.protocol
    , port = config.proxy.port
    )
    AppContext.initialize(config, discover)

    given system: ActorSystem[Any] = ActorSystem(Behaviors.empty[Any], "hls-backend-remat-spec")

    val tsPayload = {
      val pkt = Array.fill[Byte](HlsSegmentPacer.PacketSize)(0x44.toByte)
      pkt(0) = 0x47.toByte
      pkt(1) = 0x01.toByte
      pkt(2) = 0x00.toByte
      pkt(3) = 0x10.toByte
      ByteString(pkt)
    }

    val playlistBody =
      """#EXTM3U
        |#EXT-X-VERSION:3
        |#EXT-X-TARGETDURATION:1
        |#EXT-X-MEDIA-SEQUENCE:1
        |#EXTINF:0.5,
        |seg1.ts
        |""".stripMargin

    val route = concat(
      path("pl.m3u8") {
        get {
          complete(HttpEntity(ContentTypes.`text/plain(UTF-8)`, playlistBody))
        }
      }
    , path("seg1.ts") {
        get {
          complete(HttpEntity(ContentTypes.`application/octet-stream`, tsPayload))
        }
      }
    )

    val binding = Await.result(Http(system.classicSystem).newServerAt("127.0.0.1", 0).bind(route), 5.seconds)
    try {
      val port = binding.localAddress.getPort
      val segDonePromise = new AtomicReference(Promise[Unit]())

      val sharedSource = HlsBackend.stream(
        playlistUrl = s"http://127.0.0.1:$port/pl.m3u8"
      , label = "test-remat"
      , liveEdgeCount = 1
      , onSeqAdvanced = seq => {
          if (seq >= 2) {
            val _ = segDonePromise.get().trySuccess(())
          }
        }
      )

      def runOnce(): ByteString = {
        val done = Promise[Unit]()
        segDonePromise.set(done)
        val (killSwitch, streamFuture) = sharedSource
          .viaMat(KillSwitches.single)(Keep.right)
          .toMat(Sink.fold(ByteString.empty)(_ ++ _))(Keep.both)
          .run()
        Await.result(done.future, 5.seconds)
        killSwitch.shutdown()
        streamFuture.futureValue
      }

      val first = runOnce()
      val second = runOnce()
      val _ = first shouldBe tsPayload
      second shouldBe tsPayload
    } finally {
      val _ = Await.result(binding.terminate(2.seconds), 5.seconds)
      system.terminate()
      val _ = Await.result(system.whenTerminated, 5.seconds)
    }
  }
}
