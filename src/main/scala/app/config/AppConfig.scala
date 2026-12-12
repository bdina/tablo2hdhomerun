package app.config

import ConfigTypes.{DeviceId, HostAddress, HttpProtocol, Port}

import EnvReaders._

final case class TabloCredentials(
  email: String
, password: String
)

final case class TabloAuthEnv(
  email: Option[String]
, password: Option[String]
) {
  def credentials: Option[TabloCredentials] =
    for {
      email <- email
      password <- password
    } yield TabloCredentials(email, password)
}

final case class TabloConfig(
  ip: HostAddress
, protocol: HttpProtocol = HttpProtocol.Http
, port: Port = Port.DefaultTablo
, gen: TabloGen
, deviceName: Option[String]
, hashKey: String
, deviceKey: String
) {
  def ipHost: String = ip.hostString

  def deviceBaseUri: String = s"${protocol.value}://${ip.hostString}:${port.value}"
}

final case class ProxyConfig(
  ip: HostAddress
, port: Port = Port.DefaultProxy
, deviceId: DeviceId = DeviceId.Default
, tunerCount: Option[Int] = None
, enableUdpDiscovery: Boolean = true
, enableHlsEndpoint: Boolean = true
, enableMetricsEndpoint: Boolean = true
, idleGraceSec: Int = 180
, enablePreRollKeepAlive: Boolean = true
, preRollIntervalMs: Int = 100
, preRollPackets: Int = 7
, tunerStatePollIntervalSec: Int = 30
, serviceMetricsIntervalSec: Int = 60
) {
  def bindHost: String = ip.hostString
  def bindPort: Int = port.value
  def effectiveTunerCount: Int = tunerCount.getOrElse(2)
}

final case class ResilientHlsConfig(
  stallTimeoutSec: Int
, tuneTimeoutSec: Int
, retryDelaySec: Int
, maxRetryDelaySec: Int
, recoveryTimeoutSec: Int
, enableSlateVideo: Boolean
)

final case class HlsStreamConfig(
  heartbeatSec: Int
, pollFailuresMax: Int
, recoveryLiveEdgeSegments: Int = 3
, maxStallSec: Int = 60
, playlistTimeoutSec: Int = 8
, segmentTimeoutSec: Int = 12
, paceSegments: Boolean = true
, paceRatio: Double = 0.88
, paceTickMs: Int = 25
, initialBurstSegments: Int = 2
)

final case class StreamConfig(
  backend: StreamBackendKind
, resilient: ResilientHlsConfig
, hls: HlsStreamConfig
, metricsIntervalSec: Int = 30
, freezeThresholdSec: Int = 10
, audioLossTimeoutSec: Int = 30
, primeAudioBeforeKeyframe: Boolean = true
, preAudioMaxPackets: Int = 4096
, gopReplayEnabled: Boolean = true
, gopReplayMaxMb: Int = 8
, gopReplayMaxSec: Double = 4.5
)

final case class LoggingConfig(
  logLevel: Option[String]
, pekkoLogLevel: Option[String]
)

final case class AppConfig(
  tablo: TabloConfig
, proxy: ProxyConfig
, stream: StreamConfig
, mediaRoot: Option[String]
)

final case class Loaded(
  config: AppConfig
, tabloAuth: TabloAuthEnv
, logging: LoggingConfig
)

object AppConfig {
  private val DefaultHashKey = "6l8jU5N43cEilqItmT3U2M2PFM3qPziilXqau9ys"
  private val DefaultDeviceKey = "ljpg6ZkwShVv8aI12E2LP55Ep8vq1uYDPvX0DdTB"

  private def clampInt(value: Int, min: Int, max: Int): Int =
    math.max(min, math.min(max, value))

  private def clampDouble(value: Double, min: Double, max: Double, default: Double): Double =
    if (!value.isNaN && !value.isInfinite) math.max(min, math.min(max, value))
    else default

  def load(): Loaded = loadFrom(sys.env.get)

  def load(env: Map[String, String]): Loaded = loadFrom(key => env.get(key))

  def loadFrom(get: EnvGet): Loaded = {
    val gen = getTabloGen(get)
    val defaultTabloPort = if (gen.isFourthGen) Port.DefaultTabloFourthGen.value else Port.DefaultTablo.value
    val tablo = TabloConfig(
      ip = getHostAddress(get, "TABLO_IP", "127.0.0.1")
    , port = Port(getInt(get, "TABLO_PORT", defaultTabloPort))
    , gen = gen
    , deviceName = get("TABLO_DEVICE_NAME")
    , hashKey = get("TABLO_HASH_KEY").orElse(get("HashKey")).getOrElse(DefaultHashKey)
    , deviceKey = get("TABLO_DEVICE_KEY").orElse(get("DeviceKey")).getOrElse(DefaultDeviceKey)
    )
    val proxy = ProxyConfig(
      ip = getHostAddress(get, "PROXY_IP", "127.0.0.1")
    , port = Port(getInt(get, "PROXY_PORT", Port.DefaultProxy.value))
    , deviceId = DeviceId(getOrElse(get, "DEVICE_ID", DeviceId.Default))
    , tunerCount = get("TUNER_COUNT").flatMap(s => scala.util.Try(s.trim.toInt).toOption)
    , enableUdpDiscovery = getBoolTrue(get, "ENABLE_UDP_DISCOVERY", true)
    , enableHlsEndpoint = getBoolTrue(get, "ENABLE_HLS_ENDPOINT", true)
    , enableMetricsEndpoint = getBoolTrue(get, "ENABLE_METRICS_ENDPOINT", true)
    , idleGraceSec = getInt(get, "SESSION_IDLE_GRACE_SEC", 180)
    , enablePreRollKeepAlive = getBoolTrue(get, "STREAM_PRE_ROLL_KEEP_ALIVE", true)
    , preRollIntervalMs = getInt(get, "STREAM_PRE_ROLL_INTERVAL_MS", 100)
    , preRollPackets = getInt(get, "STREAM_PRE_ROLL_PACKETS", 7)
    , tunerStatePollIntervalSec = getInt(get, "TUNER_STATE_POLL_INTERVAL_SEC", 30)
    , serviceMetricsIntervalSec = getInt(get, "SERVICE_METRICS_INTERVAL_SEC", 60)
    )
    val resilient = ResilientHlsConfig(
      stallTimeoutSec = getInt(get, "STREAM_STALL_TIMEOUT_SEC", 45)
    , tuneTimeoutSec = getInt(get, "STREAM_TUNE_TIMEOUT_SEC", 30)
    , retryDelaySec = getInt(get, "STREAM_RETRY_DELAY_SEC", 1)
    , maxRetryDelaySec = getInt(get, "STREAM_MAX_RETRY_DELAY_SEC", 15)
    , recoveryTimeoutSec = getInt(get, "STREAM_RECOVERY_TIMEOUT_SEC", 0)
    , enableSlateVideo = getBoolTrue(get, "STREAM_ENABLE_SLATE_VIDEO", false)
    )
    val hls = HlsStreamConfig(
      heartbeatSec = getInt(get, "STREAM_HLS_HEARTBEAT_SEC", 60)
    , pollFailuresMax = getInt(get, "STREAM_HLS_POLL_FAILURES_MAX", 4)
    , recoveryLiveEdgeSegments = getInt(get, "STREAM_RECOVERY_LIVE_EDGE_SEGMENTS", 3)
    , maxStallSec = getInt(get, "STREAM_HLS_MAX_STALL_SEC", 60)
    , playlistTimeoutSec = clampInt(getInt(get, "STREAM_HLS_PLAYLIST_TIMEOUT_SEC", 8), 1, 60)
    , segmentTimeoutSec = clampInt(getInt(get, "STREAM_HLS_SEGMENT_TIMEOUT_SEC", 12), 2, 60)
    , paceSegments = getBoolTrue(get, "STREAM_HLS_PACE_SEGMENTS", true)
    , paceRatio = clampDouble(getDouble(get, "STREAM_HLS_PACE_RATIO", 0.88), 0.50, 0.98, 0.88)
    , paceTickMs = clampInt(getInt(get, "STREAM_HLS_PACE_TICK_MS", 25), 10, 100)
    , initialBurstSegments = clampInt(getInt(get, "STREAM_HLS_INITIAL_BURST_SEGMENTS", 2), 0, 10)
    )
    val stream = StreamConfig(
      backend = getStreamBackend(get)
    , resilient = resilient
    , hls = hls
    , metricsIntervalSec = getInt(get, "STREAM_METRICS_INTERVAL_SEC", 30)
    , freezeThresholdSec = getInt(get, "STREAM_FREEZE_THRESHOLD_SEC", 10)
    , audioLossTimeoutSec = getInt(get, "STREAM_AUDIO_LOSS_TIMEOUT_SEC", 30)
    , primeAudioBeforeKeyframe = getBoolTrue(get, "STREAM_PRIME_AUDIO_BEFORE_KEYFRAME", true)
    , preAudioMaxPackets = clampInt(getInt(get, "STREAM_PRE_AUDIO_MAX_PACKETS", 4096), 0, 8192)
    , gopReplayEnabled = getBoolTrue(get, "STREAM_GOP_REPLAY_ENABLED", true)
    , gopReplayMaxMb = clampInt(getInt(get, "STREAM_GOP_REPLAY_MAX_MB", 8), 0, 32)
    , gopReplayMaxSec = clampDouble(getDouble(get, "STREAM_GOP_REPLAY_MAX_SEC", 4.5), 0.0, 10.0, 4.5)
    )
    val logging = LoggingConfig(
      logLevel = get("LOG_LEVEL")
    , pekkoLogLevel = get("PEKKO_LOG_LEVEL").orElse(get("LOG_LEVEL"))
    )
    val tabloAuth = TabloAuthEnv(
      email = get("TABLO_EMAIL")
    , password = get("TABLO_PASSWORD")
    )
    Loaded(
      config = AppConfig(
        tablo = tablo
      , proxy = proxy
      , stream = stream
      , mediaRoot = get("MEDIA_ROOT")
      )
    , tabloAuth = tabloAuth
    , logging = logging
    )
  }
}