package app.stream

import org.apache.pekko.NotUsed
import org.apache.pekko.stream.{Attributes, FlowShape, Inlet, Outlet}
import org.apache.pekko.stream.scaladsl.Flow
import org.apache.pekko.stream.stage.{GraphStage, GraphStageLogic, InHandler, OutHandler, TimerGraphStageLogic}
import org.apache.pekko.util.ByteString

import scala.concurrent.duration._

object HlsSegmentPacer {
  val PacketSize: Int = 188
  private val PaceTimerKey = "pace-tick"
  private val MaxSegmentDurationSec = 3600.0
  private val MaxPaceRatio = 1.0
  private val MinTickMs = 10
  private val MaxTickMs = 1000
  private val MaxBurstSegments = 1000

  final case class Config(
    enabled: Boolean = true
  , paceRatio: Double = 0.88
  , tickMs: Int = 25
  , initialBurstSegments: Int = 2
  )

  private def clampDouble(value: Double, min: Double, max: Double, default: Double): Double =
    if (!value.isNaN && !value.isInfinite) math.max(min, math.min(max, value))
    else default

  private def clampInt(value: Int, min: Int, max: Int): Int =
    math.max(min, math.min(max, value))

  def paceSegment(
    segmentDurationSec: Double
  , segmentOrdinal: Long
  , hasQueuedSegments: () => Boolean
  , config: Config
  , onSegmentPaced: () => Unit = () => ()
  ): Flow[ByteString, ByteString, NotUsed] = {
    val safeDurationSec = clampDouble(segmentDurationSec, 0.0, MaxSegmentDurationSec, 0.0)
    val safePaceRatio = clampDouble(config.paceRatio, 0.0, MaxPaceRatio, 0.0)
    val safeTickMs = clampInt(config.tickMs, MinTickMs, MaxTickMs)
    val safeBurstSegments = clampInt(config.initialBurstSegments, 0, MaxBurstSegments)

    if (
      !config.enabled ||
      segmentOrdinal <= safeBurstSegments.toLong ||
      safeDurationSec <= 0.2 ||
      safePaceRatio <= 0.0
    ) {
      Flow[ByteString]
    } else {
      Flow.fromGraph(
        new PacerStage(
          segmentDurationSec = safeDurationSec
        , paceRatio = safePaceRatio
        , tickMs = safeTickMs
        , hasQueuedSegments = hasQueuedSegments
        , onSegmentPaced = onSegmentPaced
        )
      )
    }
  }

  private final class PacerStage(
    segmentDurationSec: Double
  , paceRatio: Double
  , tickMs: Int
  , hasQueuedSegments: () => Boolean
  , onSegmentPaced: () => Unit
  ) extends GraphStage[FlowShape[ByteString, ByteString]] {
    val in: Inlet[ByteString] = Inlet("HlsSegmentPacer.in")
    val out: Outlet[ByteString] = Outlet("HlsSegmentPacer.out")
    override val shape: FlowShape[ByteString, ByteString] = FlowShape(in, out)

    override def createLogic(attrs: Attributes): GraphStageLogic = new TimerGraphStageLogic(shape) {
      private val targetSpanNanos: Long = math.max(0L, (segmentDurationSec * paceRatio * 1000000000.0).toLong)
      private val tickInterval: FiniteDuration = tickMs.millis
      private val tickNanos: Long = tickInterval.toNanos

      private var startNanos: Long = 0L
      private var nextEmitNanos: Long = 0L
      private var buffer: ByteString = ByteString.empty
      private var upstreamFinished: Boolean = false
      private var fastDrain: Boolean = false
      private var recordedMetric: Boolean = false

      override def preStart(): Unit = {
        val now = System.nanoTime()
        startNanos = now
        nextEmitNanos = now
        if (hasQueuedSegments()) {
          fastDrain = true
        } else {
          // Download single segment at LAN speed so Tablo's HTTP socket closes quickly.
          pull(in)
        }
      }

      private def tryEmit(nowNanos: Long): Unit = {
        if (!fastDrain && (hasQueuedSegments() || nowNanos >= startNanos + targetSpanNanos)) {
          fastDrain = true
          cancelTimer(PaceTimerKey)
        }

        if (fastDrain) {
          if (buffer.nonEmpty && isAvailable(out)) {
            val outBs = buffer
            buffer = ByteString.empty
            push(out, outBs)
            if (upstreamFinished) {
              completeStage()
            }
          } else if (buffer.isEmpty && upstreamFinished) {
            completeStage()
          } else if (buffer.isEmpty && isAvailable(out) && !isClosed(in) && !hasBeenPulled(in)) {
            pull(in)
          }
        } else if (buffer.isEmpty && upstreamFinished) {
          cancelTimer(PaceTimerKey)
          completeStage()
        } else if (isAvailable(out)) {
          if (buffer.length < PacketSize) {
            if (upstreamFinished) {
              if (buffer.nonEmpty) {
                val outBs = buffer
                buffer = ByteString.empty
                push(out, outBs)
              }
              cancelTimer(PaceTimerKey)
              completeStage()
            } else if (!isClosed(in) && !hasBeenPulled(in)) {
              pull(in)
            }
          } else if (nowNanos < nextEmitNanos) {
            if (!isTimerActive(PaceTimerKey)) {
              scheduleOnce(PaceTimerKey, (nextEmitNanos - nowNanos).nanos)
            }
          } else {
            val remainingNanos = math.max(0L, (startNanos + targetSpanNanos) - nowNanos)
            val remainingTicks = math.max(1L, (remainingNanos + tickNanos - 1L) / tickNanos)
            val wholePackets = buffer.length / PacketSize
            val packetsToSend =
              math.max(1, math.min(wholePackets.toLong, (wholePackets.toLong + remainingTicks - 1L) / remainingTicks).toInt)
            val sliceBytes = packetsToSend * PacketSize
            val slice = buffer.take(sliceBytes)
            buffer = buffer.drop(sliceBytes).compact
            if (!recordedMetric) {
              recordedMetric = true
              onSegmentPaced()
            }
            nextEmitNanos = nowNanos + tickNanos
            push(out, slice)
            if (buffer.isEmpty && upstreamFinished) {
              cancelTimer(PaceTimerKey)
              completeStage()
            } else if (buffer.nonEmpty && !isTimerActive(PaceTimerKey)) {
              scheduleOnce(PaceTimerKey, tickInterval)
            }
          }
        }
      }

      setHandler(in, new InHandler {
        override def onPush(): Unit = {
          val chunk = grab(in)
          if (fastDrain && buffer.isEmpty) {
            if (isAvailable(out)) {
              push(out, chunk)
            } else {
              buffer = chunk
            }
          } else {
            buffer = buffer ++ chunk
            if (!fastDrain && !isClosed(in) && !hasBeenPulled(in)) {
              pull(in)
            }
            tryEmit(System.nanoTime())
          }
        }

        override def onUpstreamFinish(): Unit = {
          upstreamFinished = true
          tryEmit(System.nanoTime())
        }
      })

      setHandler(out, new OutHandler {
        override def onPull(): Unit =
          tryEmit(System.nanoTime())
      })

      override def onTimer(timerKey: Any): Unit =
        if (timerKey == PaceTimerKey) {
          tryEmit(System.nanoTime())
        }
    }
  }
}
