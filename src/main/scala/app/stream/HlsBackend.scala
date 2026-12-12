package app.stream

import org.apache.pekko

import pekko.actor.typed.ActorSystem

import pekko.http.scaladsl

import scaladsl.Http
import scaladsl.model.{HttpRequest, HttpResponse, StatusCodes}
import scaladsl.model.headers.{ByteRange, Range}

import pekko.stream.OverflowStrategy
import pekko.stream.scaladsl.Source
import pekko.util.ByteString

import org.apache.pekko.pattern.after
import org.slf4j.LoggerFactory

import app.AppContext
import app.sys.LogConfig
import com.scalarometer.statistics.StopWatch

import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.{Failure, Success}

object HlsBackend extends StreamBackend {
  val log = LoggerFactory.getLogger(this.getClass)
  override def name: String = "hls"
  val defaultPollSec: Int = 2

  type HlsError = app.stream.HlsError
  val HlsError = app.stream.HlsError

  private[stream] def pollOutcomeToFuture(
    outcome: HlsPlaylistPoller.Outcome
  ): Future[Option[(HlsPlaylistPoller.PollState, Seq[HlsPlaylistPoller.SegmentInfo])]] =
    outcome match {
      case HlsPlaylistPoller.Emit(next, segments) => Future.successful(Some((next, segments)))
      case HlsPlaylistPoller.Fail(err) => Future.failed(err)
    }

  private[app] def executeWithTimeout[A](
    requestFuture: => Future[HttpResponse]
  , timeout: FiniteDuration
  , scheduler: pekko.actor.Scheduler
  , isClosed: () => Boolean = () => false
  , onTimeoutError: Long => HlsError = HlsError.PlaylistTimeout.apply
  )(
    handleResponse: (HttpResponse, FiniteDuration) => Future[A]
  )(using ec: scala.concurrent.ExecutionContext, mat: pekko.stream.Materializer): Future[A] =
    if (isClosed()) {
      Future.failed(HlsError.SessionEnded)
    } else {
      val safeTimeout = if (timeout.toMillis > 0L) timeout else 1.second
      val deadlineNanos = System.nanoTime() + safeTimeout.toNanos
      val promise = scala.concurrent.Promise[A]()
      val timedOut = new java.util.concurrent.atomic.AtomicBoolean(false)
      val timeoutTask = scheduler.scheduleOnce(safeTimeout) {
        if (timedOut.compareAndSet(false, true)) {
          val _ = promise.tryFailure(onTimeoutError(safeTimeout.toMillis))
        }
      }(using ec)

      requestFuture.onComplete {
        case Success(response) =>
          if (timedOut.get() || isClosed() || promise.isCompleted) {
            val _ = timeoutTask.cancel()
            val _ = response.entity.discardBytes()
            if (isClosed()) {
              val _ = promise.tryFailure(HlsError.SessionEnded)
            }
          } else {
            val remaining = math.max(1L, deadlineNanos - System.nanoTime()).nanos
            handleResponse(response, remaining).onComplete {
              case Failure(_: java.util.concurrent.TimeoutException) =>
                val _ = timeoutTask.cancel()
                if (timedOut.compareAndSet(false, true)) {
                  val _ = promise.tryFailure(onTimeoutError(safeTimeout.toMillis))
                }
              case result =>
                val _ = timeoutTask.cancel()
                val _ = promise.tryComplete(result)
            }(using ec)
          }
        case Failure(ex) =>
          val _ = timeoutTask.cancel()
          val _ = promise.tryFailure(ex)
      }(using ec)

      promise.future
    }

  type SegmentInfo = HlsPlaylistPoller.SegmentInfo
  type PollState = HlsPlaylistPoller.PollState
  type WithMaterializer[A] = pekko.stream.Materializer ?=> A

  override def stream(
    playlistUrl: String
  , label: String = ""
  , initialSeq: Int = 0
  , onSeqAdvanced: Int => Unit = _ => ()
  , liveEdgeCount: Int = HlsPlaylistPoller.liveEdgeSegmentCount
  , checkSessionAlive: () => Future[Boolean] = () => Future.successful(true)
  , metricsCollector: Option[StreamMetrics.HlsCollector] = None
  , initialEmittedKeys: Set[String] = Set.empty
  , onSegmentKeyCompleted: String => Unit = _ => ()
  )(using system: ActorSystem[?]): Source[ByteString, ?] = {
    given ec: scala.concurrent.ExecutionContext = system.executionContext
    given pekko.stream.Materializer = pekko.stream.SystemMaterializer(system).materializer
    val http = Http(system.classicSystem)
    val hlsConfig = AppContext.config.stream.hls
    val heartbeatSec = hlsConfig.heartbeatSec
    val playlistTimeout = math.max(1, hlsConfig.playlistTimeoutSec).seconds
    val segmentTimeout = math.max(2, hlsConfig.segmentTimeoutSec).seconds
    val scheduler: pekko.actor.Scheduler = system.classicSystem.scheduler
    val pacerConfig = HlsSegmentPacer.Config(
      enabled = hlsConfig.paceSegments
    , paceRatio = hlsConfig.paceRatio
    , tickMs = hlsConfig.paceTickMs
    , initialBurstSegments = hlsConfig.initialBurstSegments
    )
    def fetchPlaylistBody(url: String, isClosed: () => Boolean): WithMaterializer[Future[String]] =
      fetchPlaylist(url, HlsPlaylistFetch.Validators(), isClosed).flatMap {
        case Left(body) => Future.successful(body)
        case Right(_) => Future.failed(HlsError.UnexpectedNotModified)
      }
    def fetchPlaylist(
      url: String
    , validators: HlsPlaylistFetch.Validators
    , isClosed: () => Boolean
    ): WithMaterializer[Future[Either[String, Unit]]] = {
      val headers = HlsPlaylistFetch.conditionalHeaders(validators)
      val request = HttpRequest(uri = url).withHeaders(headers)
      executeWithTimeout(http.singleRequest(request), playlistTimeout, scheduler, isClosed) { (response, remaining) =>
        if (response.status == StatusCodes.NotModified) {
          val _ = response.entity.discardBytes()
          Future.successful(Right(()))
        } else if (response.status.isSuccess()) {
          response.entity.toStrict(remaining).map(strict => Left(strict.data.utf8String))
        } else {
          val _ = response.entity.discardBytes()
          Future.failed(HlsError.PlaylistFetchError(response.status))
        }
      }
    }
    def fetchPlaylistWithState(
      state: PollState
    , isClosed: () => Boolean
    ): WithMaterializer[Future[(PollState, Option[String])]] = {
      val validators = HlsPlaylistFetch.fromPollState(state)
      val headers = HlsPlaylistFetch.conditionalHeaders(validators)
      val request = HttpRequest(uri = state.baseUrl).withHeaders(headers)
      executeWithTimeout(http.singleRequest(request), playlistTimeout, scheduler, isClosed) { (response, remaining) =>
        val responseValidators = HlsPlaylistFetch.extractValidators(response.headers)
        val nextValidators = HlsPlaylistFetch.Validators(
          etag = responseValidators.etag.orElse(validators.etag)
        , lastModified = responseValidators.lastModified.orElse(validators.lastModified)
        )
        val nextState = HlsPlaylistFetch.applyToPollState(state, nextValidators)
        if (response.status == StatusCodes.NotModified) {
          val _ = response.entity.discardBytes()
          Future.successful((nextState, None))
        } else if (response.status.isSuccess()) {
          response.entity.toStrict(remaining).map(strict => (nextState, Some(strict.data.utf8String)))
        } else {
          val _ = response.entity.discardBytes()
          Future.failed(HlsError.PlaylistFetchError(response.status))
        }
      }
    }
    def fetchSegmentSource(
      url: String
    , byteRange: Option[(Long, Long)]
    , isClosed: () => Boolean
    ): Source[ByteString, ?] = {
      val maxSegmentRetries = 3
      val segmentRetryDelay = 500.millis
      def retryAfter(retriesLeft: Int, message: String, nextSource: => Source[ByteString, ?]): Source[ByteString, pekko.NotUsed] =
        if (isClosed()) {
          Source.empty[ByteString]
        } else {
          metricsCollector.foreach(_.onSegmentRetry())
          log.warn("[stream:hls] segment retry label={} reason={} retriesLeft={}", label, message, retriesLeft)
          Source
            .futureSource(after(segmentRetryDelay, scheduler)(Future.successful(nextSource)))
            .mapMaterializedValue(_ => pekko.NotUsed)
        }
      def failSource(error: HlsError): Source[ByteString, ?] = Source.failed(error)
      def attemptFetch(retriesLeft: Int): Source[ByteString, ?] =
        if (isClosed()) {
          Source.empty[ByteString]
        } else {
          byteRange match {
            case Some((offset, length)) if !HlsSegmentFetch.isSafeByteRange(offset, length) =>
              log.warn("[stream:hls] skipping segment with invalid byte range label={} offset={} length={} url={}", label, offset, length, url)
              Source.empty[ByteString]
            case _ =>
              val request = HlsSegmentFetch.safeByteRange(byteRange) match {
                case Some((offset, length)) =>
                  log.debug("[stream:hls] segment range fetch label={} offset={} length={} url={}", label, offset, length, url)
                  HttpRequest(uri = url).addHeader(Range(ByteRange(offset, offset + length - 1)))
                case None =>
                  HttpRequest(uri = url)
              }
              Source.futureSource(
                executeWithTimeout(http.singleRequest(request), segmentTimeout, scheduler, isClosed, HlsError.SegmentTimeout.apply) { (response, _) =>
                  Future.successful {
                    HlsSegmentFetch.decideSegmentResponse(
                      response.status
                    , response.headers
                    , byteRange
                    , retriesLeft
                    ) match {
                      case HlsSegmentFetch.Accept =>
                        val bytesSeen = new java.util.concurrent.atomic.AtomicLong(0L)
                        response.entity.dataBytes
                          .idleTimeout(segmentTimeout)
                          .map { chunk =>
                            val _ = bytesSeen.addAndGet(chunk.size.toLong)
                            chunk
                          }
                          .recoverWithRetries(
                            1
                          , {
                              case _ if isClosed() =>
                                Source.empty[ByteString]
                              case ex: java.util.concurrent.TimeoutException if retriesLeft > 0 && bytesSeen.get() == 0L && !isClosed() =>
                                retryAfter(retriesLeft, s"segment body timeout: ${ex.getMessage}", attemptFetch(retriesLeft - 1))
                            }
                          )
                      case HlsSegmentFetch.Retry(reason) if retriesLeft > 0 =>
                        val _ = response.entity.discardBytes()
                        retryAfter(retriesLeft, reason, attemptFetch(retriesLeft - 1))
                      case HlsSegmentFetch.Retry(_) =>
                        val _ = response.entity.discardBytes()
                        failSource(HlsError.SegmentNotReady)
                      case HlsSegmentFetch.Fail(err) =>
                        val _ = response.entity.discardBytes()
                        failSource(err)
                    }
                  }
                }.recover {
                  case _ if isClosed() =>
                    Source.empty[ByteString]
                  case ex if retriesLeft > 0 && !isClosed() =>
                    retryAfter(retriesLeft, s"segment fetch error: ${ex.getMessage}", attemptFetch(retriesLeft - 1))
                }
              ).mapMaterializedValue(_ => pekko.NotUsed)
          }
        }
      attemptFetch(maxSegmentRetries)
    }
    def resolveMediaPlaylistUrl(url: String, isClosed: () => Boolean): WithMaterializer[Future[String]] =
      if (isClosed()) {
        Future.successful(url)
      } else {
        fetchPlaylistBody(url, isClosed).flatMap { body =>
          val lines = body.linesIterator.map(_.trim).filter(_.nonEmpty).toVector
          val isMaster = lines.exists(_.startsWith("#EXT-X-STREAM-INF"))
          if (isMaster) {
            val variantUriOpt = lines.zipWithIndex.find(_._1.startsWith("#EXT-X-STREAM-INF")).flatMap { case (_, i) =>
              if (i + 1 < lines.length) {
                val next = lines(i + 1).trim
                if (!next.startsWith("#") && next.nonEmpty) Some(next) else None
              } else None
            }
            variantUriOpt match {
              case Some(relative) =>
                val resolved = M3U8.resolveSegmentUri(relative, url)
                log.debug("[stream:hls] master playlist variant={}", resolved)
                resolveMediaPlaylistUrl(resolved, isClosed)
              case None => Future.successful(url)
            }
          } else {
            val playlist = M3U8.parse(body)
            if (playlist.segments.nonEmpty) {
              Future.successful(url)
            } else {
              val m3u8Line = lines.find(line => !line.startsWith("#") && line.contains(".m3u8"))
              m3u8Line match {
                case Some(relative) =>
                  val resolved = M3U8.resolveSegmentUri(relative, url)
                  if (isClosed()) Future.successful(resolved)
                  else fetchPlaylistBody(resolved, isClosed).map(_ => resolved)
                case None => Future.successful(url)
              }
            }
          }
        }
      }
    def pollIntervalMsFromState(state: PollState): Long =
      HlsPlaylistPoller.pollDelayMs(
        state
      , state.lastAdvanced
      , state.lastTargetDuration
      , defaultPollSec
      )
    def step(
      state: PollState
    , isClosed: () => Boolean
    ): WithMaterializer[Future[Option[(PollState, Seq[SegmentInfo])]]] = {
      val doFetch: () => Future[Option[(PollState, Seq[SegmentInfo])]] = () =>
        if (isClosed()) {
          Future.successful(None)
        } else {
          val pollStart = StopWatch.Marker.now
          fetchPlaylistWithState(state, isClosed)
            .andThen { case _ =>
              if (!isClosed()) {
                metricsCollector.foreach(_.onPlaylistPolled(pollStart.elapsed))
              }
            }
            .map { case (fetchedState, bodyOpt) =>
              if (isClosed()) {
                HlsPlaylistPoller.Emit(fetchedState, Seq.empty)
              } else {
                bodyOpt match {
                  case None =>
                    log.debug("[stream:hls] playlist not-modified label={} lastSeq={}", label, fetchedState.lastSeq)
                    HlsPlaylistPoller.onPlaylistNotModified(fetchedState)
                  case Some(body) =>
                    val playlist = M3U8.parse(body)
                    log.debug(
                      "[stream:hls] playlist label={} version={} target={} mediaSequence={} segments={} pollDelayMs={}"
                    , label
                    , playlist.version.map(_.toString).getOrElse("unknown")
                    , playlist.targetDuration
                    , playlist.mediaSequence
                    , playlist.segments.size
                    , pollIntervalMsFromState(fetchedState)
                    )
                    HlsPlaylistPoller.onPlaylist(
                      fetchedState
                    , playlist
                    , defaultPollSec
                    )
                }
              }
            }
            .recover { case ex =>
              if (isClosed()) {
                HlsPlaylistPoller.Emit(state, Seq.empty)
              } else {
                val outcome = HlsPlaylistPoller.onFetchError(state, hlsConfig.pollFailuresMax, ex)
                outcome match {
                  case HlsPlaylistPoller.Emit(_, _) =>
                    log.warn("[stream:hls] poll failed retrying label={} error={}", label, ex.getMessage)
                  case HlsPlaylistPoller.Fail(_) =>
                    log.warn("[stream:hls] poll failed label={} error={}", label, ex.getMessage)
                }
                outcome
              }
            }
            .flatMap { rawOutcome =>
              if (isClosed()) {
                Future.successful(HlsPlaylistPoller.Emit(state, Seq.empty))
              } else {
                HlsPlaylistPoller.resolveStallOutcome(
                  rawOutcome
                , () => if (isClosed()) Future.successful(true) else checkSessionAlive()
                , state
                , hlsConfig.pollFailuresMax
                , hlsConfig.maxStallSec
                , onProbe = reason =>
                    log.info(
                      "[stream:hls] playlist stalled, probing session liveness label={} reason={} stallPolls={} lastSeq={}"
                    , label
                    , reason.label
                    , state.stallPolls + 1
                    , state.lastSeq
                    )
                )
              }
            }
            .flatMap { outcome =>
              if (isClosed()) {
                Future.successful(None)
              } else {
                outcome match {
                  case HlsPlaylistPoller.Fail(err) =>
                    log.warn("[stream:hls] retune label={} reason={}", label, err.getMessage)
                    Future.failed(err)
                  case HlsPlaylistPoller.Emit(next, segments) =>
                    if (next.stallPolls > state.stallPolls) {
                      metricsCollector.foreach(_.onStallPoll())
                    }
                    if (state.lastSeq == 0 && next.lastSeq > 0 && segments.isEmpty) {
                      log.info(
                        "[stream:hls] suppressing stale retune segments label={} throughSeq={}"
                      , label
                      , next.lastSeq - 1
                      )
                    }
                    if (next.fetchFailures > state.fetchFailures && segments.isEmpty) {
                      log.info(
                        "[stream:hls] playlist fetch retry ({}/{}) label={}"
                      , next.fetchFailures
                      , hlsConfig.pollFailuresMax
                      , label
                      )
                    }
                    segments.headOption.foreach { head =>
                      if (state.stallPolls >= HlsPlaylistPoller.sessionProbeMinPolls) {
                        log.info(
                          "[stream:hls] playlist resumed after stall label={} stallPolls={} seq={}"
                        , label
                        , state.stallPolls
                        , head.sequence
                        )
                      }
                      if (state.lastSeq > 0 && head.sequence > state.lastSeq) {
                        val gap = head.sequence - state.lastSeq
                        metricsCollector.foreach(_.onSequenceGap(gap))
                        log.warn(
                          "[stream:hls] sequence gap detected label={} expected={} received={} gap={}"
                        , label
                        , state.lastSeq
                        , head.sequence
                        , gap
                        )
                      }
                      if (!state.loggedFirstSegment) {
                        val lastSeq = segments.lastOption.map(_.sequence).getOrElse(head.sequence)
                        val rangeDesc = HlsSegmentFetch.safeByteRange(head.byteRange).map { case (o, l) => s" range=$o-${o + l - 1}" }.getOrElse("")
                        log.info(
                          "[stream:hls] emit label={} count={} firstSeq={} lastSeq={} firstUrl={}{}"
                        , label
                        , segments.size
                        , head.sequence
                        , lastSeq
                        , LogConfig.truncate(head.url)
                        , rangeDesc
                        )
                      }
                    }
                    Future.successful(Some((next, segments)))
                }
              }
            }
        }
      val delayMs = pollIntervalMsFromState(state)
      if (isClosed()) {
        Future.successful(None)
      } else if (delayMs <= 0L) {
        doFetch()
      } else {
        val delay = delayMs.millis
        after(delay, scheduler)(Future.successful(())).flatMap(_ => doFetch())
      }
    }
    Source.lazySource { () =>
      log.info("[stream:hls] materialized label={} playlistUrl={}", label, playlistUrl)
      val bytesOut = new java.util.concurrent.atomic.AtomicLong(0L)
      val lastSeqOut = new java.util.concurrent.atomic.AtomicInteger(initialSeq)
      val lastArrivalNanos = new java.util.concurrent.atomic.AtomicLong(System.nanoTime())
      val queuedSegments = new java.util.concurrent.atomic.AtomicInteger(0)
      val emittedSegments = new java.util.concurrent.atomic.AtomicLong(0L)
      val streamClosed = new java.util.concurrent.atomic.AtomicBoolean(false)
      val isClosed: () => Boolean = () => streamClosed.get()
      val heartbeatTask = system.classicSystem.scheduler.scheduleWithFixedDelay(heartbeatSec.seconds, heartbeatSec.seconds) { () =>
        log.debug("[stream:hls] heartbeat label={} lastSeq={} bytes={}", label, lastSeqOut.get(), bytesOut.get())
      }(using ec)
      Source.futureSource(
        Future.unit.flatMap(_ => resolveMediaPlaylistUrl(playlistUrl, isClosed)).map { url =>
          log.debug("[stream:hls] resolved media playlist label={} url={}", label, url)
          Source.unfoldAsync(HlsPlaylistPoller.initial(url, initialSeq, liveEdgeCount, initialEmittedKeys))(s => step(s, isClosed))
            .mapConcat(identity)
            .map { seg =>
              val _ = queuedSegments.incrementAndGet()
              seg
            }
            .buffer(4, OverflowStrategy.backpressure)
            .flatMapConcat { seg =>
              val _ = queuedSegments.decrementAndGet()
              val segmentOrdinal = emittedSegments.incrementAndGet()
              val segStart = StopWatch.Marker.now
              val segStartNanos = segStart.timestamp
              val gapMs = (segStartNanos - lastArrivalNanos.getAndSet(segStartNanos)) / StopWatch.NanosPerMilli
              val segBytes = new java.util.concurrent.atomic.AtomicLong(0L)
              val expectedLengthOpt = HlsSegmentFetch.safeByteRange(seg.byteRange).map(_._2)
              val fetchUpstreamCompleted = new java.util.concurrent.atomic.AtomicBoolean(false)
              val keyRecorded = new java.util.concurrent.atomic.AtomicBoolean(false)
              val pacedUpstreamCompleted = new java.util.concurrent.atomic.AtomicBoolean(false)

              val fetchedSource = fetchSegmentSource(seg.url, seg.byteRange, isClosed)
                .map { chunk =>
                  val _ = segBytes.addAndGet(chunk.size)
                  chunk
                }
                .via(MpegTsSync.alignPackets)
                .concat(Source.lazySource { () =>
                  fetchUpstreamCompleted.set(true)
                  Source.empty[ByteString]
                })
                .watchTermination { (_, done) =>
                  done.onComplete {
                    case Success(_) =>
                      if (fetchUpstreamCompleted.get() && !isClosed()) {
                        val fetchMs = segStart.elapsed
                        val totalSegBytes = segBytes.get()
                        log.info(
                          "[stream:hls] segment completed label={} seq={} duration={}s bytes={} gapMs={} fetchMs={}"
                        , label
                        , seg.sequence
                        , seg.duration
                        , totalSegBytes
                        , gapMs
                        , fetchMs
                        )
                        val isShortRead = expectedLengthOpt.exists(expected => totalSegBytes < expected)
                        expectedLengthOpt.foreach { expected =>
                          if (totalSegBytes < expected) {
                            log.warn(
                              "[stream:hls] segment short read label={} seq={} expected={} received={} url={}"
                            , label
                            , seg.sequence
                            , expected
                            , totalSegBytes
                            , LogConfig.truncate(seg.url)
                            )
                          }
                        }
                        metricsCollector.foreach(_.onSegmentCompleted(gapMs, isShortRead, fetchMs))
                      }
                    case Failure(ex) =>
                      log.warn("[stream:hls] segment fetch aborted label={} seq={} error={}", label, seg.sequence, ex.getMessage)
                  }(using ec)
                }

              fetchedSource
                .via(
                  HlsSegmentPacer.paceSegment(
                    seg.duration
                  , segmentOrdinal
                  , () => queuedSegments.get() > 0
                  , pacerConfig
                  , () => metricsCollector.foreach(_.onSegmentPaced())
                  )
                )
                .map { chunk =>
                  val _ = bytesOut.addAndGet(chunk.size)
                  if (chunk.nonEmpty && !isClosed() && keyRecorded.compareAndSet(false, true)) {
                    onSegmentKeyCompleted(HlsPlaylistPoller.segmentKey(seg))
                  }
                  chunk
                }
                .concat(Source.lazySource { () =>
                  pacedUpstreamCompleted.set(true)
                  Source.empty[ByteString]
                })
                .watchTermination { (_, done) =>
                  done.onComplete {
                    case Success(_) =>
                      if (pacedUpstreamCompleted.get() && !isClosed()) {
                        if (keyRecorded.compareAndSet(false, true)) {
                          onSegmentKeyCompleted(HlsPlaylistPoller.segmentKey(seg))
                        }
                        lastSeqOut.set(seg.sequence + 1)
                        onSeqAdvanced(seg.sequence + 1)
                      }
                    case Failure(_) =>
                      ()
                  }(using ec)
                }
            }
        }
      ).watchTermination { (_, done) =>
        done.onComplete {
          case Success(_) =>
            streamClosed.set(true)
            val _ = heartbeatTask.cancel()
            log.info("[stream:hls] complete label={}", label)
          case Failure(ex) =>
            streamClosed.set(true)
            val _ = heartbeatTask.cancel()
            log.warn("[stream:hls] failed label={}", label, ex)
        }(using scala.concurrent.ExecutionContext.parasitic)
      }
    }
  }
}