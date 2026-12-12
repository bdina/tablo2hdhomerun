package app.config

import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

import ConfigTypes.{DeviceId, HttpProtocol, Port}

@RunWith(classOf[JUnitRunner])
class AppConfigSpec extends AnyFlatSpec with Matchers {

  "AppConfig.load" should "apply defaults when env is empty" in {
    val loaded = AppConfig.load(Map.empty)
    val config = loaded.config
    val _ = config.tablo.ipHost shouldBe "127.0.0.1"
    val _ = config.tablo.gen shouldBe TabloGen.FourthGen
    val _ = config.tablo.protocol shouldBe HttpProtocol.Http
    val _ = config.tablo.port shouldBe Port.DefaultTabloFourthGen
    val _ = config.tablo.deviceName shouldBe None
    val _ = config.proxy.bindHost shouldBe "127.0.0.1"
    val _ = config.proxy.port shouldBe Port.DefaultProxy
    val _ = config.proxy.deviceId shouldBe "12345678"
    val _ = config.proxy.tunerCount shouldBe None
    val _ = config.proxy.effectiveTunerCount shouldBe 2
    val _ = config.proxy.enableUdpDiscovery shouldBe true
    val _ = config.proxy.enableHlsEndpoint shouldBe true
    val _ = config.proxy.enableMetricsEndpoint shouldBe true
    val _ = config.proxy.idleGraceSec shouldBe 180
    val _ = config.proxy.enablePreRollKeepAlive shouldBe true
    val _ = config.proxy.preRollIntervalMs shouldBe 100
    val _ = config.proxy.preRollPackets shouldBe 7
    val _ = config.proxy.tunerStatePollIntervalSec shouldBe 30
    val _ = config.proxy.serviceMetricsIntervalSec shouldBe 60
    val _ = config.stream.backend shouldBe StreamBackendKind.Hls
    val _ = config.stream.metricsIntervalSec shouldBe 30
    val _ = config.stream.freezeThresholdSec shouldBe 10
    val _ = config.stream.audioLossTimeoutSec shouldBe 30
    val _ = config.stream.resilient.stallTimeoutSec shouldBe 45
    val _ = config.stream.resilient.tuneTimeoutSec shouldBe 30
    val _ = config.stream.resilient.retryDelaySec shouldBe 1
    val _ = config.stream.resilient.maxRetryDelaySec shouldBe 15
    val _ = config.stream.resilient.recoveryTimeoutSec shouldBe 0
    val _ = config.stream.resilient.enableSlateVideo shouldBe false
    val _ = config.stream.hls.heartbeatSec shouldBe 60
    val _ = config.stream.hls.pollFailuresMax shouldBe 4
    val _ = config.stream.hls.recoveryLiveEdgeSegments shouldBe 3
    val _ = config.stream.hls.maxStallSec shouldBe 60
    val _ = config.stream.hls.paceSegments shouldBe true
    val _ = config.stream.hls.paceRatio shouldBe 0.88
    val _ = config.stream.hls.paceTickMs shouldBe 25
    val _ = config.stream.hls.initialBurstSegments shouldBe 2
    val _ = config.stream.primeAudioBeforeKeyframe shouldBe true
    val _ = config.stream.preAudioMaxPackets shouldBe 4096
    val _ = config.stream.gopReplayEnabled shouldBe true
    val _ = config.stream.gopReplayMaxMb shouldBe 8
    val _ = config.stream.gopReplayMaxSec shouldBe 4.5
    val _ = config.mediaRoot shouldBe None
    val _ = loaded.tabloAuth.email shouldBe None
    val _ = loaded.tabloAuth.password shouldBe None
    val _ = loaded.tabloAuth.credentials shouldBe None
    val _ = loaded.logging.logLevel shouldBe None
    loaded.logging.pekkoLogLevel shouldBe None
  }

  it should "parse integer env vars and fall back on invalid values" in {
    val config = AppConfig.load(Map(
      "STREAM_STALL_TIMEOUT_SEC" -> "12",
      "STREAM_TUNE_TIMEOUT_SEC" -> "45",
      "STREAM_RETRY_DELAY_SEC" -> "2",
      "STREAM_MAX_RETRY_DELAY_SEC" -> "120",
      "STREAM_RECOVERY_TIMEOUT_SEC" -> "90",
      "STREAM_ENABLE_SLATE_VIDEO" -> "true",
      "SESSION_IDLE_GRACE_SEC" -> "60",
      "STREAM_PRE_ROLL_INTERVAL_MS" -> "50",
      "STREAM_PRE_ROLL_PACKETS" -> "14",
      "STREAM_RECOVERY_LIVE_EDGE_SEGMENTS" -> "5",
      "STREAM_HLS_MAX_STALL_SEC" -> "90",
      "STREAM_METRICS_INTERVAL_SEC" -> "15",
      "STREAM_FREEZE_THRESHOLD_SEC" -> "8",
      "STREAM_AUDIO_LOSS_TIMEOUT_SEC" -> "45"
    )).config
    val _ = config.stream.metricsIntervalSec shouldBe 15
    val _ = config.stream.freezeThresholdSec shouldBe 8
    val _ = config.stream.audioLossTimeoutSec shouldBe 45
    val _ = config.stream.resilient.stallTimeoutSec shouldBe 12
    val _ = config.stream.resilient.tuneTimeoutSec shouldBe 45
    val _ = config.stream.resilient.retryDelaySec shouldBe 2
    val _ = config.stream.resilient.maxRetryDelaySec shouldBe 120
    val _ = config.stream.resilient.recoveryTimeoutSec shouldBe 90
    val _ = config.stream.resilient.enableSlateVideo shouldBe true
    val _ = config.stream.hls.recoveryLiveEdgeSegments shouldBe 5
    val _ = config.stream.hls.maxStallSec shouldBe 90
    val _ = config.proxy.idleGraceSec shouldBe 60
    val _ = config.proxy.preRollIntervalMs shouldBe 50
    val _ = config.proxy.preRollPackets shouldBe 14

    val fallbackConfig = AppConfig.load(Map(
      "STREAM_STALL_TIMEOUT_SEC" -> "bad",
      "STREAM_TUNE_TIMEOUT_SEC" -> "bad",
      "STREAM_AUDIO_LOSS_TIMEOUT_SEC" -> "bad",
      "STREAM_HLS_MAX_STALL_SEC" -> "bad"
    )).config
    val _ = fallbackConfig.stream.resilient.stallTimeoutSec shouldBe 45
    val _ = fallbackConfig.stream.resilient.tuneTimeoutSec shouldBe 30
    val _ = fallbackConfig.stream.hls.recoveryLiveEdgeSegments shouldBe 3
    val _ = fallbackConfig.stream.hls.maxStallSec shouldBe 60
    val _ = fallbackConfig.stream.audioLossTimeoutSec shouldBe 30

    val disabledConfig = AppConfig.load(Map(
      "STREAM_AUDIO_LOSS_TIMEOUT_SEC" -> "0",
      "STREAM_HLS_MAX_STALL_SEC" -> "0"
    )).config
    val _ = disabledConfig.stream.audioLossTimeoutSec shouldBe 0
    disabledConfig.stream.hls.maxStallSec shouldBe 0
  }

  it should "parse bool env vars" in {
    val config = AppConfig.load(Map(
      "STREAM_PRE_ROLL_KEEP_ALIVE" -> "false"
    )).config
    config.proxy.enablePreRollKeepAlive shouldBe false
  }

  it should "resolve 4th-gen key aliases" in {
    val config = AppConfig.load(Map(
      "HashKey" -> "hash-alias",
      "DeviceKey" -> "device-alias"
    )).config
    val _ = config.tablo.hashKey shouldBe "hash-alias"
    config.tablo.deviceKey shouldBe "device-alias"
  }

  it should "use legacy tablo port by default" in {
    AppConfig.load(Map("TABLO_GEN" -> "legacy")).config.tablo.port shouldBe Port.DefaultTablo
  }

  it should "use fourth-gen tablo port by default" in {
    AppConfig.load(Map.empty).config.tablo.port shouldBe Port.DefaultTabloFourthGen
  }

  it should "support legacy tablo gen" in {
    AppConfig.load(Map("TABLO_GEN" -> "legacy")).config.tablo.gen shouldBe TabloGen.Legacy
  }

  it should "parse stream backend from env" in {
    AppConfig.load(Map("STREAM_BACKEND" -> "ffmpeg")).config.stream.backend shouldBe StreamBackendKind.Ffmpeg
  }

  it should "read logging, media, and auth env vars without retaining auth on config" in {
    val loaded = AppConfig.load(Map(
      "LOG_LEVEL" -> "debug",
      "PEKKO_LOG_LEVEL" -> "warn",
      "MEDIA_ROOT" -> "/media",
      "TABLO_EMAIL" -> "user@example.com",
      "TABLO_PASSWORD" -> "secret"
    ))
    val _ = loaded.logging.logLevel shouldBe Some("debug")
    val _ = loaded.logging.pekkoLogLevel shouldBe Some("warn")
    val _ = loaded.config.mediaRoot shouldBe Some("/media")
    val _ = loaded.tabloAuth.credentials shouldBe Some(TabloCredentials("user@example.com", "secret"))
  }

  "AppConfig.loadFrom" should "read only requested keys from a getter" in {
    val env = Map("TABLO_GEN" -> "legacy", "UNUSED" -> "ignored")
    val loaded = AppConfig.loadFrom(env.get)
    loaded.config.tablo.gen shouldBe TabloGen.Legacy
  }

  it should "parse custom proxy configuration from env" in {
    val config = AppConfig.load(Map(
      "PROXY_IP" -> "192.168.1.50",
      "PROXY_PORT" -> "9090",
      "DEVICE_ID" -> "AABBCCDD",
      "TUNER_COUNT" -> "4",
      "ENABLE_UDP_DISCOVERY" -> "false",
      "ENABLE_HLS_ENDPOINT" -> "false",
      "ENABLE_METRICS_ENDPOINT" -> "false",
      "TUNER_STATE_POLL_INTERVAL_SEC" -> "45",
      "SERVICE_METRICS_INTERVAL_SEC" -> "0"
    )).config
    val _ = config.proxy.bindHost shouldBe "192.168.1.50"
    val _ = config.proxy.port.value shouldBe 9090
    val _ = config.proxy.deviceId shouldBe "AABBCCDD"
    val _ = config.proxy.tunerCount shouldBe Some(4)
    val _ = config.proxy.effectiveTunerCount shouldBe 4
    val _ = config.proxy.enableUdpDiscovery shouldBe false
    val _ = config.proxy.enableHlsEndpoint shouldBe false
    val _ = config.proxy.enableMetricsEndpoint shouldBe false
    val _ = config.proxy.tunerStatePollIntervalSec shouldBe 45
    config.proxy.serviceMetricsIntervalSec shouldBe 0
  }

  "ConfigTypes.DeviceId" should "validate SiliconDust nibble-permutation checksums" in {
    val validIds = Seq("1030001C", "10300026", "1040001D", "10500016", "12345674")
    validIds.foreach { hex =>
      val id = DeviceId(hex)
      val _ = id.asString shouldBe hex
      id.hasValidSiliconDustChecksum shouldBe true
    }

    val invalidIds = Seq("12345678", "00000000", "FFFFFFFF", "GGGGGGGG", "1234")
    invalidIds.foreach { hex =>
      DeviceId(hex).hasValidSiliconDustChecksum shouldBe false
    }
    val _ = DeviceId("12345678").expectedCheckDigit shouldBe Some(4)
    DeviceId("   ").asString shouldBe DeviceId.Default
  }

  "AppConfig.load" should "parse, clamp, and support kill-switches for pacing, audio priming, and GOP replay config" in {
    val overridden = AppConfig.load(Map(
      "STREAM_HLS_PACE_SEGMENTS" -> "true",
      "STREAM_HLS_PACE_RATIO" -> "0.75",
      "STREAM_HLS_PACE_TICK_MS" -> "40",
      "STREAM_HLS_INITIAL_BURST_SEGMENTS" -> "4",
      "STREAM_PRIME_AUDIO_BEFORE_KEYFRAME" -> "true",
      "STREAM_PRE_AUDIO_MAX_PACKETS" -> "2048",
      "STREAM_GOP_REPLAY_ENABLED" -> "true",
      "STREAM_GOP_REPLAY_MAX_MB" -> "16",
      "STREAM_GOP_REPLAY_MAX_SEC" -> "6.25"
    )).config
    val _ = overridden.stream.hls.paceSegments shouldBe true
    val _ = overridden.stream.hls.playlistTimeoutSec shouldBe 8
    val _ = overridden.stream.hls.paceRatio shouldBe 0.75
    val _ = overridden.stream.hls.paceTickMs shouldBe 40
    val _ = overridden.stream.hls.initialBurstSegments shouldBe 4
    val _ = overridden.stream.primeAudioBeforeKeyframe shouldBe true
    val _ = overridden.stream.preAudioMaxPackets shouldBe 2048
    val _ = overridden.stream.gopReplayEnabled shouldBe true
    val _ = overridden.stream.gopReplayMaxMb shouldBe 16
    val _ = overridden.stream.gopReplayMaxSec shouldBe 6.25

    val clampedLow = AppConfig.load(Map(
      "STREAM_HLS_PACE_RATIO" -> "0.10",
      "STREAM_HLS_PACE_TICK_MS" -> "1",
      "STREAM_HLS_INITIAL_BURST_SEGMENTS" -> "-3",
      "STREAM_PRE_AUDIO_MAX_PACKETS" -> "-10",
      "STREAM_GOP_REPLAY_MAX_MB" -> "-2",
      "STREAM_GOP_REPLAY_MAX_SEC" -> "-1.5"
    )).config
    val _ = clampedLow.stream.hls.paceRatio shouldBe 0.50
    val _ = clampedLow.stream.hls.paceTickMs shouldBe 10
    val _ = clampedLow.stream.hls.initialBurstSegments shouldBe 0
    val _ = clampedLow.stream.preAudioMaxPackets shouldBe 0
    val _ = clampedLow.stream.gopReplayMaxMb shouldBe 0
    val _ = clampedLow.stream.gopReplayMaxSec shouldBe 0.0

    val clampedHigh = AppConfig.load(Map(
      "STREAM_HLS_PACE_RATIO" -> "1.50",
      "STREAM_HLS_PACE_TICK_MS" -> "500",
      "STREAM_HLS_INITIAL_BURST_SEGMENTS" -> "25",
      "STREAM_PRE_AUDIO_MAX_PACKETS" -> "20000",
      "STREAM_GOP_REPLAY_MAX_MB" -> "64",
      "STREAM_GOP_REPLAY_MAX_SEC" -> "25.0"
    )).config
    val _ = clampedHigh.stream.hls.paceRatio shouldBe 0.98
    val _ = clampedHigh.stream.hls.paceTickMs shouldBe 100
    val _ = clampedHigh.stream.hls.initialBurstSegments shouldBe 10
    val _ = clampedHigh.stream.preAudioMaxPackets shouldBe 8192
    val _ = clampedHigh.stream.gopReplayMaxMb shouldBe 32
    val _ = clampedHigh.stream.gopReplayMaxSec shouldBe 10.0

    Seq("bad", "NaN", "Infinity", "-Infinity").foreach { invalidDouble =>
      val invalid = AppConfig.load(Map(
        "STREAM_HLS_PACE_RATIO" -> invalidDouble,
        "STREAM_GOP_REPLAY_MAX_SEC" -> invalidDouble
      )).config
      val _ = invalid.stream.hls.paceRatio shouldBe 0.88
      val _ = invalid.stream.gopReplayMaxSec shouldBe 4.5
    }

    val killSwitch = AppConfig.load(Map(
      "STREAM_HLS_PACE_SEGMENTS" -> "false",
      "STREAM_HLS_INITIAL_BURST_SEGMENTS" -> "0",
      "STREAM_PRIME_AUDIO_BEFORE_KEYFRAME" -> "false",
      "STREAM_PRE_AUDIO_MAX_PACKETS" -> "0",
      "STREAM_GOP_REPLAY_ENABLED" -> "false",
      "STREAM_GOP_REPLAY_MAX_MB" -> "0",
      "STREAM_GOP_REPLAY_MAX_SEC" -> "0.0"
    )).config
    val _ = killSwitch.stream.hls.paceSegments shouldBe false
    val _ = killSwitch.stream.hls.initialBurstSegments shouldBe 0
    val _ = killSwitch.stream.primeAudioBeforeKeyframe shouldBe false
    val _ = killSwitch.stream.preAudioMaxPackets shouldBe 0
    val _ = killSwitch.stream.gopReplayEnabled shouldBe false
    val _ = killSwitch.stream.gopReplayMaxMb shouldBe 0
    killSwitch.stream.gopReplayMaxSec shouldBe 0.0
  }

  it should "parse and clamp STREAM_HLS_PLAYLIST_TIMEOUT_SEC" in {
    val _ = AppConfig.load(Map.empty).config.stream.hls.playlistTimeoutSec shouldBe 8
    val _ = AppConfig.load(Map("STREAM_HLS_PLAYLIST_TIMEOUT_SEC" -> "12")).config.stream.hls.playlistTimeoutSec shouldBe 12
    val _ = AppConfig.load(Map("STREAM_HLS_PLAYLIST_TIMEOUT_SEC" -> "0")).config.stream.hls.playlistTimeoutSec shouldBe 1
    val _ = AppConfig.load(Map("STREAM_HLS_PLAYLIST_TIMEOUT_SEC" -> "-5")).config.stream.hls.playlistTimeoutSec shouldBe 1
    val _ = AppConfig.load(Map("STREAM_HLS_PLAYLIST_TIMEOUT_SEC" -> "120")).config.stream.hls.playlistTimeoutSec shouldBe 60
    AppConfig.load(Map("STREAM_HLS_PLAYLIST_TIMEOUT_SEC" -> "bad")).config.stream.hls.playlistTimeoutSec shouldBe 8
  }

  it should "parse and clamp STREAM_HLS_SEGMENT_TIMEOUT_SEC" in {
    val _ = AppConfig.load(Map.empty).config.stream.hls.segmentTimeoutSec shouldBe 12
    val _ = AppConfig.load(Map("STREAM_HLS_SEGMENT_TIMEOUT_SEC" -> "20")).config.stream.hls.segmentTimeoutSec shouldBe 20
    val _ = AppConfig.load(Map("STREAM_HLS_SEGMENT_TIMEOUT_SEC" -> "0")).config.stream.hls.segmentTimeoutSec shouldBe 2
    val _ = AppConfig.load(Map("STREAM_HLS_SEGMENT_TIMEOUT_SEC" -> "-5")).config.stream.hls.segmentTimeoutSec shouldBe 2
    val _ = AppConfig.load(Map("STREAM_HLS_SEGMENT_TIMEOUT_SEC" -> "1")).config.stream.hls.segmentTimeoutSec shouldBe 2
    val _ = AppConfig.load(Map("STREAM_HLS_SEGMENT_TIMEOUT_SEC" -> "180")).config.stream.hls.segmentTimeoutSec shouldBe 60
    AppConfig.load(Map("STREAM_HLS_SEGMENT_TIMEOUT_SEC" -> "bad")).config.stream.hls.segmentTimeoutSec shouldBe 12
  }
}
