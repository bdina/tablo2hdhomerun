package app

import org.apache.pekko

import pekko.actor.CoordinatedShutdown
import pekko.actor.typed.scaladsl.Behaviors
import pekko.actor.typed.{ActorSystem, Behavior}
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.{HttpResponse, StatusCodes}
import pekko.http.scaladsl.server.Directives.{complete, extractRequest, handleRejections}
import pekko.http.scaladsl.server.{RejectionHandler, Route}
import pekko.http.scaladsl.server.RouteConcatenation._

import java.nio.file.Paths

import org.slf4j.LoggerFactory

import scala.concurrent.duration._
import scala.io.StdIn
import scala.util.{Failure, Success, Try}

import app.config.{AppConfig, TabloAuthEnv, TabloGen}
import app.metrics.ServiceMetrics
import app.sys.LogConfig
import app.tuner.TabloLegacy.Response.Discover

@main def tablo2hdhomerunApp(args: String*): Unit = {
  if (args.contains("--healthcheck")) {
    val (host, port) = Tablo2HDHomeRun.healthcheckTarget(scala.sys.env.get)
    val ok = Tablo2HDHomeRun.checkHealth(host, port)
    System.exit(if (ok) 0 else 1)
  }
  val loaded = AppConfig.load()
  LogConfig.configure(loaded.logging)
  val daemon = args.contains("-d")
  Dependencies.verify(loaded.config)
  Tablo2HDHomeRun.start(loaded.config, loaded.tabloAuth, daemon)
}

object AppContext {
  @volatile private var _config: AppConfig = scala.compiletime.uninitialized
  @volatile private var _discover: Discover = scala.compiletime.uninitialized
  @volatile private var _system: ActorSystem[pekko.NotUsed] = scala.compiletime.uninitialized
  @volatile private var _metrics: ServiceMetrics | Null = null

  def config: AppConfig = _config
  def discover: Discover = _discover
  def updateDiscover(discover: Discover): Unit = { _discover = discover }
  def system: ActorSystem[pekko.NotUsed] = _system

  def metrics: ServiceMetrics = {
    val existing = _metrics
    if (existing != null) existing
    else synchronized {
      val current = _metrics
      if (current != null) current
      else {
        val created = new ServiceMetrics()
        _metrics = created
        created
      }
    }
  }

  private[app] def initializeMetrics(metrics: ServiceMetrics): Unit = {
    _metrics = metrics
  }

  private[app] def initialize(config: AppConfig, discover: Discover): Unit = {
    _config = config
    _discover = discover
  }

  private[app] def initialize(system: ActorSystem[pekko.NotUsed]): Unit = { _system = system }
}

object Dependencies {
  val log = LoggerFactory.getLogger(this.getClass)

  import scala.sys.process._
  val devNull = ProcessLogger(_ => {}, _ => {})

  def verify(config: AppConfig) = {
    if (!config.stream.backend.isHls) {
      val ffmpegCheck = Try { "ffmpeg -version".!<(devNull) }.getOrElse(-1)
      if (ffmpegCheck != 0) {
        log.error("[startup] missing dependency name=ffmpeg")
        System.exit(1)
      }
    }
  }
}

object Tablo2HDHomeRun {
  val log = LoggerFactory.getLogger(this.getClass)

  def start(config: AppConfig, tabloAuth: TabloAuthEnv, daemon: Boolean): Unit = {
    val discover = buildDiscover(config)
    val serviceMetrics = new ServiceMetrics()
    AppContext.initializeMetrics(serviceMetrics)
    AppContext.initialize(config, discover)
    val _ = serviceMetrics.initializeJmxIfEnabled()
    val metricsReporter = serviceMetrics.startReporter(
      intervalSec = config.proxy.serviceMetricsIntervalSec
    , flushOnClose = true
    )
    val discoveryCloser = app.tuner.HDHomeRunDiscovery.start(config)
    val system = ActorSystem(apply(config, tabloAuth, daemon), "tablo2hdhomerun-system")
    AppContext.initialize(system)
    CoordinatedShutdown(system).addTask(
      CoordinatedShutdown.PhaseBeforeActorSystemTerminate
    , "close-service-metrics"
    ) { () =>
      scala.concurrent.Future.successful {
        metricsReporter.foreach(_.close())
        serviceMetrics.unregisterJmxIfEnabled()
        pekko.Done
      }
    }
    CoordinatedShutdown(system).addTask(
      CoordinatedShutdown.PhaseActorSystemTerminate
    , "close-udp-discovery"
    ) { () =>
      scala.concurrent.Future.successful {
        discoveryCloser.close()
        pekko.Done
      }
    }
    system.whenTerminated.onComplete { _ =>
      metricsReporter.foreach(_.close())
      serviceMetrics.unregisterJmxIfEnabled()
      discoveryCloser.close()
    }(using system.executionContext)
    if (!daemon) {
      val _ = StdIn.readLine()
      val _ = CoordinatedShutdown(system).run(CoordinatedShutdown.UnknownReason)
    }
    val _ = scala.concurrent.Await.result(system.whenTerminated, scala.concurrent.duration.Duration.Inf)
  }

  private def buildDiscover(config: AppConfig): Discover =
    Discover(
      friendlyName = config.tablo.gen.discoverFriendlyName
    , localIp = config.proxy.ip
    , protocol = config.tablo.protocol
    , port = config.proxy.port
    , tunerCount = config.proxy.effectiveTunerCount
    , deviceId = config.proxy.deviceId
    )

  private[app] def healthcheckTarget(get: String => Option[String]): (String, Int) = {
    val host = get("PROXY_IP").map(_.trim).filter(_.nonEmpty).getOrElse("127.0.0.1")
    val port = get("PROXY_PORT").flatMap(_.trim.toIntOption).getOrElse(app.config.ConfigTypes.Port.DefaultProxy.value)
    (host, port)
  }

  private[app] def checkHealth(host: String, port: Int, timeoutMs: Int = 2000): Boolean =
    Try {
      val targetHost =
        if (host == "0.0.0.0" || host == "::" || host == "[::]" || host == "0:0:0:0:0:0:0:0") "127.0.0.1"
        else host
      scala.util.Using.resource(new java.net.Socket()) { socket =>
        socket.connect(new java.net.InetSocketAddress(targetHost, port), timeoutMs)
        socket.setSoTimeout(timeoutMs)
        val out = socket.getOutputStream
        val req = s"GET /discover.json HTTP/1.1\r\nHost: $targetHost:$port\r\nConnection: close\r\n\r\n"
        out.write(req.getBytes(java.nio.charset.StandardCharsets.US_ASCII))
        out.flush()
        val reader = new java.io.BufferedReader(
          new java.io.InputStreamReader(socket.getInputStream, java.nio.charset.StandardCharsets.US_ASCII)
        )
        val statusLine = Option(reader.readLine()).getOrElse("")
        statusLine.startsWith("HTTP/1.1 200") || statusLine.startsWith("HTTP/1.0 200")
      }
    }.getOrElse(false)

  private[app] def appVersion: String =
    Option(getClass.getPackage.getImplementationVersion)
      .filter(_.nonEmpty)
      .orElse {
        Try {
          Option(getClass.getResourceAsStream("/version.properties")).flatMap { in =>
            scala.util.Using.resource(in) { stream =>
              val props = new java.util.Properties()
              props.load(stream)
              Option(props.getProperty("version")).map(_.trim).filter(_.nonEmpty)
            }
          }
        }.toOption.flatten
      }
      .orElse {
        Try {
          val resources = this.getClass.getClassLoader.getResources("META-INF/MANIFEST.MF")
          Iterator.continually(resources).takeWhile(_.hasMoreElements).flatMap { e =>
            scala.util.Using.resource(e.nextElement().openStream()) { in =>
              Option(new java.util.jar.Manifest(in).getMainAttributes.getValue("App-Version"))
            }
          }.find(_.nonEmpty)
        }.toOption.flatten
      }
      .getOrElse("dev")

  def logStartupConfig(config: AppConfig): Unit =
    log.info(
      "[startup] ready version={} tabloGen={} tabloIp={} proxyIp={} proxyPort={} streamBackend={} metricsIntervalSec={} serviceMetricsIntervalSec={} enableMetricsEndpoint={} idleGraceSec={} tunerStatePollIntervalSec={} stallTimeoutSec={} tuneTimeoutSec={} recoveryTimeoutSec={} preRollKeepAlive={} hlsPaceSegments={} primeAudioBeforeKeyframe={} gopReplayEnabled={} gopReplayMaxMb={} gopReplayMaxSec={} mediaRoot={}"
    , appVersion
    , config.tablo.gen.envValue
    , config.tablo.ipHost
    , config.proxy.bindHost
    , config.proxy.bindPort
    , config.stream.backend.envValue
    , config.stream.metricsIntervalSec
    , config.proxy.serviceMetricsIntervalSec
    , config.proxy.enableMetricsEndpoint
    , config.proxy.idleGraceSec
    , config.proxy.tunerStatePollIntervalSec
    , config.stream.resilient.stallTimeoutSec
    , config.stream.resilient.tuneTimeoutSec
    , config.stream.resilient.recoveryTimeoutSec
    , config.proxy.enablePreRollKeepAlive
    , config.stream.hls.paceSegments
    , config.stream.primeAudioBeforeKeyframe
    , config.stream.gopReplayEnabled
    , config.stream.gopReplayMaxMb
    , config.stream.gopReplayMaxSec
    , config.mediaRoot.getOrElse("none")
    )

  def apply(config: AppConfig, tabloAuth: TabloAuthEnv, daemon: Boolean): Behavior[pekko.NotUsed] = Behaviors.setup { context =>
    config.mediaRoot.foreach { case root =>
      val monitor = context.spawn(app.sys.FsMonitor(), "monitor-actor", pekko.actor.typed.Props.empty)
      context.log.debug("[scan] monitor spawned root={}", root)

      given pekko.util.Timeout = pekko.util.Timeout(3, java.util.concurrent.TimeUnit.SECONDS)

      val path = Paths.get(root)
      context.ask[app.sys.FsMonitor.Watch,app.sys.FsMonitor.Ack](monitor, ref => app.sys.FsMonitor.Watch(path=path,ext=Seq("ts","mkv"),replyTo=ref)) {
        case Success(app.sys.FsMonitor.Ack(p,_)) =>
          context.log.debug("[scan] monitor ack path={}", p)
          pekko.NotUsed
        case Failure(ex) =>
          log.warn("[scan] monitor failed root={}", root, ex)
          pekko.NotUsed
      }
    }

    logStartupConfig(config)

    val maybeRoutes = config.tablo.gen match {
      case TabloGen.FourthGen =>
        given ActorSystem[?] = context.system
        app.tuner.Tablo4thGen.Auth.initialize(tabloAuth) match {
          case Failure(err) =>
            log.error("[startup] 4th gen authentication failed: {}", err.getMessage)
            None
          case Success(authContext) =>
            val tuners = config.proxy.tunerCount match {
              case Some(overrideCount) =>
                log.info("[startup] using configured tunerCount override={}", overrideCount)
                overrideCount
              case None =>
                val detected = app.tuner.Tablo4thGen.detectTunerCount(authContext)
                log.info("[startup] detected 4th gen hardware tuner count={}", detected)
                detected
            }
            if (AppContext.discover != null && AppContext.discover.TunerCount != tuners) {
              AppContext.updateDiscover(AppContext.discover.copy(TunerCount = tuners))
            }
            val lineup = context.spawn(app.tuner.Tablo4thGen.Lineup.LineupActor(authContext), "lineup-actor-4thgen")
            val sessionManager = context.spawn(
              app.tuner.Tablo4thGen.Channel.SessionManager.withCancel(
                startRunner = { (channelId, self) =>
                  app.tuner.Tablo4thGen.Channel.SessionRunner.startCancellable(
                    channelId = channelId
                  , authContext = authContext
                  , onCheckIn = (meta, hubSource, teardown, cachedHeaders) =>
                      self ! app.tuner.Tablo4thGen.Channel.SessionManager.Command.CheckIn(channelId, meta, hubSource, teardown, cachedHeaders)
                  , onFailed = cause =>
                      self ! app.tuner.Tablo4thGen.Channel.SessionManager.Command.AcquireFailed(channelId, cause)
                  , onUpstreamEnded = endedLeaseId =>
                      self ! app.tuner.Tablo4thGen.Channel.SessionManager.Command.UpstreamEnded(channelId, endedLeaseId)
                  , onSessionUnhealthy = (unhealthyLeaseId, reason) =>
                      self ! app.tuner.Tablo4thGen.Channel.SessionManager.Command.SessionUnhealthy(channelId, unhealthyLeaseId, reason)
                  )
                }
              , totalTuners = tuners
              , idleGrace = config.proxy.idleGraceSec.seconds
              )
            , "session-manager-4thgen"
            )
            val tunerStateActor = context.spawn(
              app.tuner.Tablo4thGen.TunerState.TunerStateActor()
            , "tuner-state-actor-4thgen"
            )
            val tunerStateKillSwitch =
              if (config.proxy.tunerStatePollIntervalSec > 0) {
                Some(
                  app.tuner.Tablo4thGen.TunerState.startStream(
                    tunerStateActor = tunerStateActor
                  , sessionManager = sessionManager
                  , authContext = authContext
                  , pollInterval = config.proxy.tunerStatePollIntervalSec.seconds
                  )
                )
              } else None
            CoordinatedShutdown(context.system).addTask(
              CoordinatedShutdown.PhaseServiceRequestsDone
            , "release-tablo-sessions"
            ) { () =>
              import org.apache.pekko.actor.typed.scaladsl.AskPattern._
              tunerStateKillSwitch.foreach(_.shutdown())
              given pekko.util.Timeout = pekko.util.Timeout(8.seconds)
              given pekko.actor.typed.Scheduler = context.system.scheduler
              sessionManager.ask(ref => app.tuner.Tablo4thGen.Channel.SessionManager.Request.ShutdownAll(ref))
            }
            Some(app.tuner.Tablo4thGen.routes(lineup, sessionManager, authContext))
        }
      case TabloGen.Legacy =>
        given ActorSystem[?] = context.system
        val tuners = config.proxy.tunerCount match {
          case Some(overrideCount) =>
            log.info("[startup] using configured tunerCount override={}", overrideCount)
            overrideCount
          case None =>
            val detected = app.tuner.TabloLegacy.detectTunerCount(config)
            log.info("[startup] detected legacy hardware tuner count={}", detected)
            detected
        }
        if (AppContext.discover != null && AppContext.discover.TunerCount != tuners) {
          AppContext.updateDiscover(AppContext.discover.copy(TunerCount = tuners))
        }
        val legacyGaugeHandle = AppContext.metrics.registerSessionGauges(
          tunersCapacity = () => tuners
        , sessionsLive = () => Channel.activeStreamCount
        , sessionsOpening = () => 0
        , sessionsIdleGrace = () => 0
        , clientsActive = () => Channel.activeStreamCount
        )
        CoordinatedShutdown(context.system).addTask(
          CoordinatedShutdown.PhaseServiceRequestsDone
        , "close-legacy-metrics-gauges"
        ) { () =>
          scala.concurrent.Future.successful {
            legacyGaugeHandle.close()
            pekko.Done
          }
        }
        val lineup = context.spawn(Lineup.LineupActor(), "lineup-actor", pekko.actor.typed.Props.empty)
        Some(Response.Discover.route ~ Lineup.route(lineup) ~ Channel.route(lineup) ~ Guide.route ~ Favicon.route)
    }

    maybeRoutes match {
      case Some(routes) =>
        val metricsRoute = ServiceMetrics.route(config.proxy.enableMetricsEndpoint, AppContext.metrics)
        startHttp(config, metricsRoute ~ routes, daemon)
        Behaviors.empty
      case None =>
        Behaviors.stopped
    }
  }

  inline given system: ActorSystem[pekko.NotUsed] = AppContext.system

  inline given ec: scala.concurrent.ExecutionContext = system.executionContext

  val Response = app.tuner.TabloLegacy.Response
  val Lineup = app.tuner.TabloLegacy.Lineup
  val Guide = app.tuner.TabloLegacy.Guide
  val Channel = app.tuner.TabloLegacy.Channel
  val Favicon = app.tuner.TabloLegacy.Favicon

  lazy val HttpCtx = Http()
  def startHttp(config: AppConfig, routes: Route, daemon: Boolean): Unit = {
    val loggedRejectionHandler =
      RejectionHandler
        .newBuilder()
        .handleNotFound { // Handle the case where no route matched (empty rejections)
          extractRequest { request =>
            log.warn("[http] not found method={} path={}", request.method.value, request.uri.path)
            complete(HttpResponse(StatusCodes.NotFound, entity = "Resource not found"))
          }
        }
        .result() // Add other handlers for specific rejections if needed

    val bindingFuture =
      Http()
        .newServerAt(config.proxy.bindHost, config.proxy.bindPort)
        .bind {
          handleRejections(loggedRejectionHandler) { routes }
        }

    CoordinatedShutdown(system).addTask(
      CoordinatedShutdown.PhaseServiceUnbind
    , "unbind-http"
    ) { () =>
      bindingFuture.flatMap(_.unbind())(using ec)
    }

    val break = if (daemon) "CTRL-C" else "RETURN"
    val url = s"http://${config.proxy.bindHost}:${config.proxy.bindPort}"
    val modeText = config.tablo.gen.startupModeText
    val message = s"Server now online$modeText. Please navigate to ${url}\nPress ${break} to stop..."

    println(message)
  }
}