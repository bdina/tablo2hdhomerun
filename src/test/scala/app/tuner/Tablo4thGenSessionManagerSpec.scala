package app.tuner

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.util.ByteString
import org.junit.runner.RunWith
import org.scalatest.concurrent.Eventually
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike
import org.scalatestplus.junit.JUnitRunner

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import scala.concurrent.duration._

@RunWith(classOf[JUnitRunner])
class Tablo4thGenSessionManagerSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers with Eventually {

  import Tablo4thGen.Channel.SessionManager
  import SessionManager.{Command, Request, Response, RejectReason, TabloSessionMeta}

  private def meta(token: String = "tok-1"): TabloSessionMeta =
    TabloSessionMeta(token, None, Some(165), "http://example.com/pl.m3u8")

  private def hubSource: Source[ByteString, NotUsed] =
    Source.repeat(ByteString(1, 2, 3)).take(8)

  private def spawnManager(
    startRunner: (String, ActorRef[Request]) => Unit
  , totalTuners: Int = 4
  , idleGrace: FiniteDuration = 200.millis
  ): ActorRef[Request] =
    testKit.spawn(SessionManager(startRunner, totalTuners, idleGrace))

  "SessionManager" should {

    "call startRunner once for Opening and enqueue a second Acquire" in {
      val runnerCalls = new AtomicInteger(0)
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager { (channelId, self) =>
        val _ = runnerCalls.incrementAndGet()
        selfRef.set(self)
        val _ = channelId shouldBe "ch-1"
        ()
      }
      val probeA = testKit.createTestProbe[Response.Acquire]()
      val probeB = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-1", "client-a", probeA.ref)
      mgr ! Request.Acquire("ch-1", "client-b", probeB.ref)

      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        val _ = runnerCalls.get() shouldBe 1
        selfRef.get() should not be null
      }

      selfRef.get() ! Command.CheckIn("ch-1", meta(), hubSource, () => ())
      val _ = probeA.expectMessageType[Response.Attached]
      val _ = probeB.expectMessageType[Response.Attached]
    }

    "reject waiters on AcquireFailed and clear the entry" in {
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager { (_, self) => selfRef.set(self) }
      val probe = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-fail", "client-a", probe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }

      selfRef.get() ! Command.AcquireFailed("ch-fail", new RuntimeException("watch failed"))
      val rejected = probe.expectMessageType[Response.Rejected]
      val _ = rejected.reason match {
        case RejectReason.Failed(ex) =>
          ex.getMessage shouldBe "watch failed"
        case other => fail(s"unexpected $other")
      }

      val probe2 = testKit.createTestProbe[Response.Acquire]()
      val runnerCalls = new AtomicInteger(0)
      val mgr2 = spawnManager { (_, self) =>
        val _ = runnerCalls.incrementAndGet()
        self ! Command.CheckIn("ch-fail", meta(), hubSource, () => ())
      }
      mgr2 ! Request.Acquire("ch-fail", "client-b", probe2.ref)
      val _ = probe2.expectMessageType[Response.Attached]
      runnerCalls.get() shouldBe 1
    }

    "attach a second Live client and keep session until last Release" in {
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val teardownCount = new AtomicInteger(0)
      val mgr = spawnManager({ (_, self) => selfRef.set(self) }, idleGrace = 5.seconds)
      val probeA = testKit.createTestProbe[Response.Acquire]()
      val probeB = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-live", "client-a", probeA.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }
      selfRef.get() ! Command.CheckIn("ch-live", meta(), hubSource, () => { val _ = teardownCount.incrementAndGet() })
      val _ = probeA.expectMessageType[Response.Attached]

      mgr ! Request.Acquire("ch-live", "client-b", probeB.ref)
      val _ = probeB.expectMessageType[Response.Attached]

      mgr ! Request.Release("ch-live", "client-a")
      Thread.sleep(100)
      val _ = teardownCount.get() shouldBe 0

      mgr ! Request.Release("ch-live", "client-b")
      Thread.sleep(100)
      teardownCount.get() shouldBe 0
    }

    "cancel IdleGrace on Acquire without calling startRunner again" in {
      val runnerCalls = new AtomicInteger(0)
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val teardownCount = new AtomicInteger(0)
      val mgr = spawnManager(
        startRunner = { (_, self) =>
          val _ = runnerCalls.incrementAndGet()
          selfRef.set(self)
        }
      , idleGrace = 2.seconds
      )
      val probeA = testKit.createTestProbe[Response.Acquire]()
      val probeB = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-grace", "client-a", probeA.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }
      selfRef.get() ! Command.CheckIn("ch-grace", meta(), hubSource, () => { val _ = teardownCount.incrementAndGet() })
      val _ = probeA.expectMessageType[Response.Attached]

      mgr ! Request.Release("ch-grace", "client-a")
      mgr ! Request.Acquire("ch-grace", "client-b", probeB.ref)
      val _ = probeB.expectMessageType[Response.Attached]
      val _ = runnerCalls.get() shouldBe 1
      teardownCount.get() shouldBe 0
    }

    "invoke teardown once after IdleGrace expires" in {
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val teardownCount = new AtomicInteger(0)
      val mgr = spawnManager(
        startRunner = { (_, self) => selfRef.set(self) }
      , idleGrace = 150.millis
      )
      val probe = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-expire", "client-a", probe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }
      selfRef.get() ! Command.CheckIn("ch-expire", meta(), hubSource, () => { val _ = teardownCount.incrementAndGet() })
      val _ = probe.expectMessageType[Response.Attached]

      mgr ! Request.Release("ch-expire", "client-a")
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        teardownCount.get() shouldBe 1
      }

      val runnerCalls = new AtomicInteger(0)
      val mgr2 = spawnManager(
        startRunner = { (_, self) =>
          val _ = runnerCalls.incrementAndGet()
          self ! Command.CheckIn("ch-expire", meta("tok-2"), hubSource, () => ())
        }
      , idleGrace = 150.millis
      )
      val probe2 = testKit.createTestProbe[Response.Acquire]()
      mgr2 ! Request.Acquire("ch-expire", "client-b", probe2.ref)
      val _ = probe2.expectMessageType[Response.Attached]
      runnerCalls.get() shouldBe 1
    }

    "reject a new channel when at tuner capacity but allow attach on existing channel" in {
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager(
        startRunner = { (_, self) => selfRef.set(self) }
      , totalTuners = 1
      , idleGrace = 5.seconds
      )
      val probeA = testKit.createTestProbe[Response.Acquire]()
      val probeB = testKit.createTestProbe[Response.Acquire]()
      val probeC = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-cap", "client-a", probeA.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }
      selfRef.get() ! Command.CheckIn("ch-cap", meta(), hubSource, () => ())
      val _ = probeA.expectMessageType[Response.Attached]

      mgr ! Request.Acquire("ch-other", "client-b", probeB.ref)
      val _ = probeB.expectMessage(Response.Rejected(RejectReason.NoTuners))

      mgr ! Request.Acquire("ch-cap", "client-c", probeC.ref)
      val _ = probeC.expectMessageType[Response.Attached]
    }

    "teardown on unexpected CheckIn when not Opening" in {
      val teardownCount = new AtomicInteger(0)
      val mgr = spawnManager(startRunner = (_, _) => ())
      mgr ! Command.CheckIn("ch-unexpected", meta(), hubSource, () => { val _ = teardownCount.incrementAndGet() })
      eventually(timeout(3.seconds), interval(50.millis)) {
        teardownCount.get() shouldBe 1
      }
    }

    "prime attached clients with cached headers when available" in {
      import app.stream.MpegTsSync
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager { (_, self) => selfRef.set(self) }
      val probe = testKit.createTestProbe[Response.Acquire]()

      val patPacket = ByteString(Array.fill[Byte](188)(0x11.toByte))
      val pmtPacket = ByteString(Array.fill[Byte](188)(0x22.toByte))
      val headers = MpegTsSync.CachedHeaders(Some(patPacket), Some(pmtPacket))
      val cachedHeadersRef = new AtomicReference(headers)

      mgr ! Request.Acquire("ch-prime", "client-a", probe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }

      val payload = ByteString("live-data")
      val source = Source.single(payload)

      selfRef.get() ! Command.CheckIn("ch-prime", meta(), source, () => (), cachedHeadersRef)
      val attached = probe.expectMessageType[Response.Attached]
      val outBytes = attached.source.runWith(org.apache.pekko.stream.scaladsl.Sink.fold(ByteString.empty)(_ ++ _)).futureValue

      val _ = outBytes.take(188) shouldBe MpegTsSync.MPEGTS_DISCONTINUITY_PACKET
      val _ = outBytes.slice(188, 376) shouldBe patPacket
      val _ = outBytes.slice(376, 564) shouldBe pmtPacket
      outBytes.drop(564) shouldBe payload
    }

    "expose defaultIdleGrace as 180 seconds by default" in {
      val _ = SessionManager.defaultIdleGrace shouldBe 180.seconds
      SessionManager.IdleGrace shouldBe 180.seconds
    }

    "persist channel headers in channelHeaderCache across session lifecycles" in {
      import app.stream.MpegTsSync
      SessionManager.clearCachedHeaders()
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val teardownCount = new AtomicInteger(0)
      val mgr = spawnManager(
        startRunner = { (_, self) => selfRef.set(self) }
      , totalTuners = 2
      , idleGrace = 100.millis
      )
      val probe = testKit.createTestProbe[Response.Acquire]()

      val patPacket = ByteString(Array.fill[Byte](188)(0x33.toByte))
      val pmtPacket = ByteString(Array.fill[Byte](188)(0x44.toByte))
      val headers = MpegTsSync.CachedHeaders(Some(patPacket), Some(pmtPacket))
      val cachedHeadersRef = new AtomicReference(headers)

      mgr ! Request.Acquire("ch-persist", "client-1", probe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }

      val payload = ByteString("stream-data")
      val source = Source.single(payload)

      selfRef.get() ! Command.CheckIn("ch-persist", meta(), source, () => { val _ = teardownCount.incrementAndGet() }, cachedHeadersRef)
      val _ = probe.expectMessageType[Response.Attached]

      // Headers should now be in the persistent cache
      val cached = SessionManager.getCachedHeaders("ch-persist")
      val _ = cached.pat shouldBe Some(patPacket)
      val _ = cached.pmt shouldBe Some(pmtPacket)

      // Release client to trigger idle-grace and eventual teardown
      mgr ! Request.Release("ch-persist", "client-1")
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        teardownCount.get() shouldBe 1
      }

      // Headers should remain in the persistent cache even after session removal
      val afterTeardown = SessionManager.getCachedHeaders("ch-persist")
      val _ = afterTeardown.pat shouldBe Some(patPacket)
      afterTeardown.pmt shouldBe Some(pmtPacket)
    }

    "populate cachedHeadersRef in attachClient from channelHeaderCache when ref is empty" in {
      import app.stream.MpegTsSync
      SessionManager.clearCachedHeaders()
      val patPacket = ByteString(Array.fill[Byte](188)(0x55.toByte))
      val pmtPacket = ByteString(Array.fill[Byte](188)(0x66.toByte))
      val headers = MpegTsSync.CachedHeaders(Some(patPacket), Some(pmtPacket))
      SessionManager.setCachedHeaders("ch-fallback", headers)

      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager { (_, self) => selfRef.set(self) }
      val probe = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-fallback", "client-fb", probe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }

      val emptyRef = new AtomicReference(MpegTsSync.CachedHeaders())
      val payload = ByteString("stream-fallback")
      val source = Source.single(payload)

      selfRef.get() ! Command.CheckIn("ch-fallback", meta(), source, () => (), emptyRef)
      val attached = probe.expectMessageType[Response.Attached]
      val outBytes = attached.source.runWith(org.apache.pekko.stream.scaladsl.Sink.fold(ByteString.empty)(_ ++ _)).futureValue

      // Out bytes should have been primed with headers from channelHeaderCache
      val _ = outBytes.take(188) shouldBe MpegTsSync.MPEGTS_DISCONTINUITY_PACKET
      val _ = outBytes.slice(188, 376) shouldBe patPacket
      val _ = outBytes.slice(376, 564) shouldBe pmtPacket
      val _ = outBytes.drop(564) shouldBe payload

      // emptyRef should now have been updated with fallback headers
      val _ = emptyRef.get().pat shouldBe Some(patPacket)
      emptyRef.get().pmt shouldBe Some(pmtPacket)
    }

    "drain hubSource during IdleGrace to avoid backpressuring upstream" in {
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager(
        startRunner = { (_, self) => selfRef.set(self) }
      , idleGrace = 2.seconds
      )
      val probeA = testKit.createTestProbe[Response.Acquire]()
      val probeB = testKit.createTestProbe[Response.Acquire]()

      val drainedCounter = new AtomicInteger(0)
      val hub = Source.repeat(ByteString(1, 2, 3, 4))
        .map { bs =>
          val _ = drainedCounter.incrementAndGet()
          bs
        }

      mgr ! Request.Acquire("ch-drain-test", "client-1", probeA.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }
      selfRef.get() ! Command.CheckIn("ch-drain-test", meta(), hub, () => ())
      val attachedA = probeA.expectMessageType[Response.Attached]

      // Client A takes 2 elements then finishes
      val clientAFut = attachedA.source.take(2).runWith(org.apache.pekko.stream.scaladsl.Sink.seq)
      val _ = clientAFut.futureValue.length shouldBe 2

      // Release Client A: manager transitions to IdleGrace and attaches drain sink
      mgr ! Request.Release("ch-drain-test", "client-1")

      // In IdleGrace, drain sink continues consuming elements so upstream doesn't stall
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        drainedCounter.get() should be > 2
      }

      // Client B acquires during IdleGrace: cancels timer and shuts down drain switch
      mgr ! Request.Acquire("ch-drain-test", "client-2", probeB.ref)
      val attachedB = probeB.expectMessageType[Response.Attached]
      val clientBFut = attachedB.source.take(2).runWith(org.apache.pekko.stream.scaladsl.Sink.seq)
      val _ = clientBFut.futureValue.length shouldBe 2
    }

    "tear down and remove a Live session on UpstreamEnded so the next Acquire starts a new runner" in {
      val runnerCalls = new AtomicInteger(0)
      val teardownCalls = new AtomicInteger(0)
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager({ (_, self) =>
        val _ = runnerCalls.incrementAndGet()
        selfRef.set(self)
      }, idleGrace = 5.seconds)
      val probe = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-up-ended", "client-1", probe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }
      selfRef.get() ! Command.CheckIn("ch-up-ended", meta().copy(leaseId = "L1"), hubSource, () => {
        val _ = teardownCalls.incrementAndGet()
      })
      val _ = probe.expectMessageType[Response.Attached]

      // UpstreamEnded for lease L1 triggers immediate teardown and removal
      mgr ! Command.UpstreamEnded("ch-up-ended", "L1")
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        teardownCalls.get() shouldBe 1
      }

      // Next acquire must call startRunner again
      val probe2 = testKit.createTestProbe[Response.Acquire]()
      mgr ! Request.Acquire("ch-up-ended", "client-2", probe2.ref)
      eventually(timeout(3.seconds), interval(50.millis)) {
        runnerCalls.get() shouldBe 2
      }
    }

    "ignore UpstreamEnded with a stale leaseId" in {
      val runnerCalls = new AtomicInteger(0)
      val teardownCalls = new AtomicInteger(0)
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager({ (_, self) =>
        val _ = runnerCalls.incrementAndGet()
        selfRef.set(self)
      }, idleGrace = 5.seconds)
      val probe = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-stale-lease", "client-1", probe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }
      selfRef.get() ! Command.CheckIn("ch-stale-lease", meta().copy(leaseId = "L2"), hubSource, () => {
        val _ = teardownCalls.incrementAndGet()
      })
      val _ = probe.expectMessageType[Response.Attached]

      // UpstreamEnded with stale lease L1 should be ignored
      mgr ! Command.UpstreamEnded("ch-stale-lease", "L1")
      Thread.sleep(100)
      val _ = teardownCalls.get() shouldBe 0

      // Second acquire attaches to existing Live session without calling startRunner
      val probe2 = testKit.createTestProbe[Response.Acquire]()
      mgr ! Request.Acquire("ch-stale-lease", "client-2", probe2.ref)
      val _ = probe2.expectMessageType[Response.Attached]
      runnerCalls.get() shouldBe 1
    }

    "tear down an IdleGrace session on UpstreamEnded without waiting for grace expiry" in {
      val teardownCalls = new AtomicInteger(0)
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager({ (_, self) =>
        selfRef.set(self)
      }, idleGrace = 60.seconds)
      val probe = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-idle-ended", "client-1", probe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }
      selfRef.get() ! Command.CheckIn("ch-idle-ended", meta().copy(leaseId = "L1"), hubSource, () => {
        val _ = teardownCalls.incrementAndGet()
      })
      val _ = probe.expectMessageType[Response.Attached]

      // Client releases -> enters 60s IdleGrace
      mgr ! Request.Release("ch-idle-ended", "client-1")
      Thread.sleep(100)
      val _ = teardownCalls.get() shouldBe 0

      // UpstreamEnded arrives during IdleGrace -> teardown immediately
      mgr ! Command.UpstreamEnded("ch-idle-ended", "L1")
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        teardownCalls.get() shouldBe 1
      }

      // Later GraceExpired should not invoke teardown again
      mgr ! Command.GraceExpired("ch-idle-ended")
      Thread.sleep(100)
      teardownCalls.get() shouldBe 1
    }

    "evict oldest idle-grace session when tuners are exhausted on new channel acquire" in {
      val teardownA = new AtomicInteger(0)
      val teardownB = new AtomicInteger(0)
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager({ (_, self) =>
        selfRef.set(self)
      }, totalTuners = 2, idleGrace = 60.seconds)

      val probeA = testKit.createTestProbe[Response.Acquire]()
      val probeB = testKit.createTestProbe[Response.Acquire]()
      val probeC = testKit.createTestProbe[Response.Acquire]()

      // Acquire ch-a
      mgr ! Request.Acquire("ch-a", "client-a", probeA.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) { selfRef.get() should not be null }
      selfRef.getAndSet(null) ! Command.CheckIn("ch-a", meta(), hubSource, () => { val _ = teardownA.incrementAndGet() })
      val _ = probeA.expectMessageType[Response.Attached]

      // Acquire ch-b
      mgr ! Request.Acquire("ch-b", "client-b", probeB.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) { selfRef.get() should not be null }
      selfRef.getAndSet(null) ! Command.CheckIn("ch-b", meta(), hubSource, () => { val _ = teardownB.incrementAndGet() })
      val _ = probeB.expectMessageType[Response.Attached]

      // Release ch-a -> enters IdleGrace
      mgr ! Request.Release("ch-a", "client-a")
      Thread.sleep(50)
      val _ = teardownA.get() shouldBe 0

      // Acquire ch-c when occupied == 2 (ch-a in IdleGrace, ch-b in Live)
      mgr ! Request.Acquire("ch-c", "client-c", probeC.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        val _ = teardownA.get() shouldBe 1
        selfRef.get() should not be null
      }
      selfRef.get() ! Command.CheckIn("ch-c", meta(), hubSource, () => ())
      val _ = probeC.expectMessageType[Response.Attached]
      teardownB.get() shouldBe 0
    }

    "evict oldest idle session when multiple idle sessions exist" in {
      val teardown1 = new AtomicInteger(0)
      val teardown2 = new AtomicInteger(0)
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager({ (_, self) =>
        selfRef.set(self)
      }, totalTuners = 2, idleGrace = 60.seconds)

      val probe1 = testKit.createTestProbe[Response.Acquire]()
      val probe2 = testKit.createTestProbe[Response.Acquire]()
      val probe3 = testKit.createTestProbe[Response.Acquire]()

      // Acquire ch-1 & ch-2
      mgr ! Request.Acquire("ch-1", "c1", probe1.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) { selfRef.get() should not be null }
      selfRef.getAndSet(null) ! Command.CheckIn("ch-1", meta(), hubSource, () => { val _ = teardown1.incrementAndGet() })
      val _ = probe1.expectMessageType[Response.Attached]

      mgr ! Request.Acquire("ch-2", "c2", probe2.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) { selfRef.get() should not be null }
      selfRef.getAndSet(null) ! Command.CheckIn("ch-2", meta(), hubSource, () => { val _ = teardown2.incrementAndGet() })
      val _ = probe2.expectMessageType[Response.Attached]

      // Release ch-1 first
      mgr ! Request.Release("ch-1", "c1")
      Thread.sleep(50)
      // Release ch-2 second
      mgr ! Request.Release("ch-2", "c2")
      Thread.sleep(50)

      val _ = teardown1.get() shouldBe 0
      val _ = teardown2.get() shouldBe 0

      // Acquire ch-3 -> oldest idle session (ch-1) must be evicted, ch-2 must remain
      mgr ! Request.Acquire("ch-3", "c3", probe3.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        val _ = teardown1.get() shouldBe 1
        val _ = teardown2.get() shouldBe 0
        selfRef.get() should not be null
      }
      selfRef.get() ! Command.CheckIn("ch-3", meta(), hubSource, () => ())
      val _ = probe3.expectMessageType[Response.Attached]
      teardown2.get() shouldBe 0
    }

    "invoke cancel callback when all waiters release during Opening" in {
      val cancelCalls = new AtomicInteger(0)
      val runnerCalls = new AtomicInteger(0)
      val mgr = testKit.spawn(
        SessionManager.withCancel(
          startRunner = { (_, _) =>
            val _ = runnerCalls.incrementAndGet()
            () => { val _ = cancelCalls.incrementAndGet() }
          }
        , totalTuners = 4
        , idleGrace = 200.millis
        )
      )

      val probeA = testKit.createTestProbe[Response.Acquire]()
      val probeB = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-cancel", "client-a", probeA.ref)
      mgr ! Request.Acquire("ch-cancel", "client-b", probeB.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        runnerCalls.get() shouldBe 1
      }

      // First waiter releases: 1 waiter remains, must NOT cancel runner yet
      mgr ! Request.Release("ch-cancel", "client-a")
      Thread.sleep(50)
      val _ = cancelCalls.get() shouldBe 0

      // Second (last) waiter releases: 0 waiters remain, must cancel runner immediately
      mgr ! Request.Release("ch-cancel", "client-b")
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        cancelCalls.get() shouldBe 1
      }

      // Subsequent Acquire on the same channel starts a fresh runner
      val probeC = testKit.createTestProbe[Response.Acquire]()
      mgr ! Request.Acquire("ch-cancel", "client-c", probeC.ref)
      eventually(timeout(3.seconds), interval(50.millis)) {
        runnerCalls.get() shouldBe 2
      }
    }

    "report active and idle tuner statuses via GetTunerStatuses" in {
      import app.stream.StreamMetrics
      Tablo4thGen.Lineup.clearChannelLabels()
      Tablo4thGen.Lineup.registerChannelsFromJson(Seq(
        spray.json.JsObject(
          "GuideNumber" -> spray.json.JsString("2.1"),
          "GuideName" -> spray.json.JsString("CBS-HD"),
          "URL" -> spray.json.JsString("http://127.0.0.1:8080/channel/ch-status-1")
        )
      ))

      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager(
        startRunner = { (_, self) => selfRef.set(self) }
      , totalTuners = 2
      , idleGrace = 5.seconds
      )

      val statusProbe = testKit.createTestProbe[Seq[HDHomeRunStatus.TunerStatus]]()
      mgr ! Request.GetTunerStatuses(statusProbe.ref)
      val idleStatuses = statusProbe.receiveMessage()
      val _ = idleStatuses.size shouldBe 2
      val _ = idleStatuses(0).Resource shouldBe "tuner0"
      val _ = idleStatuses(0).VctNumber shouldBe None
      val _ = idleStatuses(1).Resource shouldBe "tuner1"
      val _ = idleStatuses(1).VctNumber shouldBe None

      val acquireProbe = testKit.createTestProbe[Response.Acquire]()
      mgr ! Request.Acquire("ch-status-1", "client-1", acquireProbe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }

      val snap = StreamMetrics.WindowSnapshot.compute(
        windowSec = 10.0
      , realPackets = 50000L
      , nullPackets = 0L
      , elementaryPackets = 48000L
      , errorPackets = 480L
      , videoFramesClean = 588L
      , videoFramesTotal = 600L // 98%
      , audioFramesClean = 300L
      , audioFramesTotal = 300L // 100%
      , keyframes = 10L
      , tei = 0L
      , ccErr = 5L
      , sliceDrops = 0L
      , ptsScrubs = 0L
      , syncLossBytes = 0L
      , ptsAdvanceTicks = 10L * 90000L
      , avSkewMs = -5L
      , hls = StreamMetrics.HlsWindowStats()
      )
      val metricsRef = new AtomicReference(snap)
      val sessionMeta = meta().copy(metricsRef = metricsRef)
      selfRef.get() ! Command.CheckIn("ch-status-1", sessionMeta, hubSource, () => ())
      val _ = acquireProbe.expectMessageType[Response.Attached]

      mgr ! Request.GetTunerStatuses(statusProbe.ref)
      val liveStatuses = statusProbe.receiveMessage()
      val _ = liveStatuses.size shouldBe 2
      val _ = liveStatuses(0).Resource shouldBe "tuner0"
      val _ = liveStatuses(0).VctNumber shouldBe Some("2.1")
      val _ = liveStatuses(0).VctName shouldBe Some("CBS-HD")
      val _ = liveStatuses(0).SignalStrengthPercent shouldBe Some(100)
      val _ = liveStatuses(0).SignalQualityPercent shouldBe Some(98)
      val _ = liveStatuses(0).SymbolQualityPercent shouldBe Some(99)
      val _ = liveStatuses(0).NetworkRate shouldBe Some(snap.networkRateBps)
      liveStatuses(1).VctNumber shouldBe None
    }

    "report active channel states via GetActiveChannelStates across opening, live, and idle-grace" in {
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager(
        startRunner = { (_, self) => selfRef.set(self) }
      , totalTuners = 2
      , idleGrace = 150.millis
      )

      val statesProbe = testKit.createTestProbe[Map[String, String]]()
      mgr ! Request.GetActiveChannelStates(statesProbe.ref)
      val _ = statesProbe.receiveMessage() shouldBe Map.empty

      val acquireProbe = testKit.createTestProbe[Response.Acquire]()
      mgr ! Request.Acquire("ch-state-1", "client-1", acquireProbe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }

      mgr ! Request.GetActiveChannelStates(statesProbe.ref)
      val _ = statesProbe.receiveMessage() shouldBe Map("ch-state-1" -> "opening")

      selfRef.get() ! Command.CheckIn("ch-state-1", meta(), hubSource, () => ())
      val _ = acquireProbe.expectMessageType[Response.Attached]

      mgr ! Request.GetActiveChannelStates(statesProbe.ref)
      val _ = statesProbe.receiveMessage() shouldBe Map("ch-state-1" -> "live")

      mgr ! Request.Release("ch-state-1", "client-1")
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        mgr ! Request.GetActiveChannelStates(statesProbe.ref)
        statesProbe.receiveMessage() shouldBe Map("ch-state-1" -> "idle-grace")
      }

      eventually(timeout(3.seconds), interval(50.millis)) {
        mgr ! Request.GetActiveChannelStates(statesProbe.ref)
        statesProbe.receiveMessage() shouldBe Map.empty
      }
    }

    "refresh IdleGrace timer on GetSessionMeta and expire once polling stops" in {
      val teardownCalls = new AtomicInteger(0)
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = spawnManager(
        startRunner = { (_, self) => selfRef.set(self) }
      , totalTuners = 2
      , idleGrace = 250.millis
      )
      val probe = testKit.createTestProbe[Response.Acquire]()
      mgr ! Request.Acquire("ch-hls-grace", "hls-ch-hls-grace", probe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }
      selfRef.get() ! Command.CheckIn("ch-hls-grace", meta(), hubSource, () => { val _ = teardownCalls.incrementAndGet() })
      val _ = probe.expectMessageType[Response.Attached]

      mgr ! Request.Release("ch-hls-grace", "hls-ch-hls-grace")

      val statesProbe = testKit.createTestProbe[Map[String, String]]()
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        mgr ! Request.GetActiveChannelStates(statesProbe.ref)
        statesProbe.receiveMessage() shouldBe Map("ch-hls-grace" -> "idle-grace")
      }

      val metaProbe = testKit.createTestProbe[Option[TabloSessionMeta]]()
      (1 to 4).foreach { _ =>
        Thread.sleep(100)
        mgr ! Request.GetSessionMeta("ch-hls-grace", metaProbe.ref)
        val _ = metaProbe.receiveMessage().isDefined shouldBe true
      }
      val _ = teardownCalls.get() shouldBe 0

      eventually(timeout(3.seconds), interval(50.millis)) {
        teardownCalls.get() shouldBe 1
      }
    }

    "tear down opening, live, and idle-grace sessions and reject waiters on ShutdownAll" in {
      val openingCancelled = new AtomicInteger(0)
      val liveTeardown = new AtomicInteger(0)
      val idleTeardown = new AtomicInteger(0)
      val openingRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = testKit.spawn(
        SessionManager.withCancel(
          startRunner = { (channelId, self) =>
            if (channelId == "ch-open") openingRef.set(self)
            () => {
              if (channelId == "ch-open") {
                val _ = openingCancelled.incrementAndGet()
              }
            }
          }
        , totalTuners = 3
        , idleGrace = 30.seconds
        )
      )

      val liveProbe = testKit.createTestProbe[Response.Acquire]()
      val idleProbe = testKit.createTestProbe[Response.Acquire]()
      val openProbe = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-live", "c-live", liveProbe.ref)
      mgr ! Request.Acquire("ch-idle", "c-idle", idleProbe.ref)
      mgr ! Request.Acquire("ch-open", "c-open", openProbe.ref)

      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        openingRef.get() should not be null
      }

      mgr ! Command.CheckIn("ch-live", meta("tok-live"), hubSource, () => { val _ = liveTeardown.incrementAndGet() })
      mgr ! Command.CheckIn("ch-idle", meta("tok-idle"), hubSource, () => { val _ = idleTeardown.incrementAndGet() })
      val _ = liveProbe.expectMessageType[Response.Attached]
      val _ = idleProbe.expectMessageType[Response.Attached]
      mgr ! Request.Release("ch-idle", "c-idle")

      val statesProbe = testKit.createTestProbe[Map[String, String]]()
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        mgr ! Request.GetActiveChannelStates(statesProbe.ref)
        statesProbe.receiveMessage() shouldBe Map(
          "ch-live" -> "live"
        , "ch-idle" -> "idle-grace"
        , "ch-open" -> "opening"
        )
      }

      val doneProbe = testKit.createTestProbe[org.apache.pekko.Done]()
      mgr ! Request.ShutdownAll(doneProbe.ref)
      val _ = doneProbe.receiveMessage() shouldBe org.apache.pekko.Done

      val _ = openProbe.receiveMessage() shouldBe Response.Rejected(RejectReason.NoTuners)
      val _ = openingCancelled.get() shouldBe 1
      val _ = liveTeardown.get() shouldBe 1
      val _ = idleTeardown.get() shouldBe 1

      mgr ! Request.GetActiveChannelStates(statesProbe.ref)
      statesProbe.receiveMessage() shouldBe Map.empty
    }

    "skip IdleGrace and tear down immediately when last client releases an unhealthy session" in {
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val teardownCount = new AtomicInteger(0)
      val healthy = new java.util.concurrent.atomic.AtomicBoolean(true)
      val mgr = spawnManager(
        startRunner = { (_, self) => selfRef.set(self) }
      , idleGrace = 30.seconds
      )
      val probe = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-unhealthy-release", "client-a", probe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }
      val unhealthyMeta = meta("tok-unhealthy").copy(leaseId = "lease-1", isHealthy = () => healthy.get())
      selfRef.get() ! Command.CheckIn("ch-unhealthy-release", unhealthyMeta, hubSource, () => { val _ = teardownCount.incrementAndGet() })
      val _ = probe.expectMessageType[Response.Attached]

      healthy.set(false)
      mgr ! Request.Release("ch-unhealthy-release", "client-a")

      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        teardownCount.get() shouldBe 1
      }
      val statesProbe = testKit.createTestProbe[Map[String, String]]()
      mgr ! Request.GetActiveChannelStates(statesProbe.ref)
      statesProbe.receiveMessage() shouldBe Map.empty
    }

    "evict an unhealthy IdleGrace session on Acquire and start a fresh runner instead of fast-attaching" in {
      val runnerCalls = new AtomicInteger(0)
      val teardownCount = new AtomicInteger(0)
      val healthy = new java.util.concurrent.atomic.AtomicBoolean(true)
      val mgr = spawnManager(
        startRunner = { (channelId, self) =>
          val attempt = runnerCalls.incrementAndGet()
          if (attempt == 1) {
            val m = meta("tok-stale").copy(leaseId = "lease-stale", isHealthy = () => healthy.get())
            self ! Command.CheckIn(channelId, m, hubSource, () => { val _ = teardownCount.incrementAndGet() })
          } else {
            val m = meta("tok-fresh").copy(leaseId = "lease-fresh")
            self ! Command.CheckIn(channelId, m, hubSource, () => ())
          }
        }
      , idleGrace = 30.seconds
      )
      val probeA = testKit.createTestProbe[Response.Acquire]()
      val probeB = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-stale-grace", "client-a", probeA.ref)
      val _ = probeA.expectMessageType[Response.Attached]
      mgr ! Request.Release("ch-stale-grace", "client-a")

      val statesProbe = testKit.createTestProbe[Map[String, String]]()
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        mgr ! Request.GetActiveChannelStates(statesProbe.ref)
        statesProbe.receiveMessage().get("ch-stale-grace") shouldBe Some("idle-grace")
      }

      // Session degrades while sitting in IdleGrace; next Acquire must evict and start a fresh tune
      healthy.set(false)
      mgr ! Request.Acquire("ch-stale-grace", "client-b", probeB.ref)
      val _ = probeB.expectMessageType[Response.Attached]
      val _ = teardownCount.get() shouldBe 1
      runnerCalls.get() shouldBe 2
    }

    "tear down IdleGrace immediately on SessionUnhealthy while leaving Live sessions untouched" in {
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val teardownCount = new AtomicInteger(0)
      val mgr = spawnManager(
        startRunner = { (_, self) => selfRef.set(self) }
      , idleGrace = 30.seconds
      )
      val probe = testKit.createTestProbe[Response.Acquire]()

      mgr ! Request.Acquire("ch-unhealthy-cmd", "client-a", probe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }
      val sessionMeta = meta("tok-cmd").copy(leaseId = "lease-cmd")
      selfRef.get() ! Command.CheckIn("ch-unhealthy-cmd", sessionMeta, hubSource, () => { val _ = teardownCount.incrementAndGet() })
      val _ = probe.expectMessageType[Response.Attached]

      // While Live (client connected), SessionUnhealthy must NOT tear down the session
      selfRef.get() ! Command.SessionUnhealthy("ch-unhealthy-cmd", "lease-cmd", "freeze-active")
      Thread.sleep(100)
      val _ = teardownCount.get() shouldBe 0

      // Once in IdleGrace (0 clients), matching lease SessionUnhealthy tears down immediately
      mgr ! Request.Release("ch-unhealthy-cmd", "client-a")
      val statesProbe = testKit.createTestProbe[Map[String, String]]()
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        mgr ! Request.GetActiveChannelStates(statesProbe.ref)
        statesProbe.receiveMessage().get("ch-unhealthy-cmd") shouldBe Some("idle-grace")
      }

      selfRef.get() ! Command.SessionUnhealthy("ch-unhealthy-cmd", "wrong-lease", "freeze-active")
      Thread.sleep(50)
      val _ = teardownCount.get() shouldBe 0

      selfRef.get() ! Command.SessionUnhealthy("ch-unhealthy-cmd", "lease-cmd", "cold-retune-attempt-2")
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        teardownCount.get() shouldBe 1
      }
      mgr ! Request.GetActiveChannelStates(statesProbe.ref)
      statesProbe.receiveMessage() shouldBe Map.empty
    }

    "update ServiceMetrics counters and scoped live gauges and unregister them on PostStop" in {
      val metrics = new app.metrics.ServiceMetrics()
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = testKit.spawn(
        SessionManager(
          startRunner = { (_, self) => selfRef.set(self) }
        , totalTuners = 1
        , idleGrace = 30.seconds
        , serviceMetrics = metrics
        )
      )

      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        val _ = metrics.registry.contains("tuners.capacity") shouldBe true
        metrics.registry.stats()("tuners.capacity").intValue() shouldBe 1
      }

      val probe1 = testKit.createTestProbe[Response.Acquire]()
      mgr ! Request.Acquire("ch-metrics-1", "client-1", probe1.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        val _ = selfRef.get() should not be null
        val _ = metrics.registry.stats()("sessions.opening").intValue() shouldBe 1
        metrics.registry.stats()("clients.active").intValue() shouldBe 1
      }

      selfRef.get() ! Command.CheckIn("ch-metrics-1", meta("tok-m1"), hubSource, () => ())
      val _ = probe1.expectMessageType[Response.Attached]
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        val snap = metrics.registry.stats()
        val _ = snap("sessions.live").intValue() shouldBe 1
        val _ = snap("sessions.opening").intValue() shouldBe 0
        val _ = snap("clients.active").intValue() shouldBe 1
        val _ = snap("sessions.opened").longValue() shouldBe 1L
        snap("sessions.attached").longValue() shouldBe 1L
      }

      val probeBusy = testKit.createTestProbe[Response.Acquire]()
      mgr ! Request.Acquire("ch-metrics-2", "client-2", probeBusy.ref)
      val _ = probeBusy.expectMessage(Response.Rejected(RejectReason.NoTuners))
      val _ = metrics.sessionsRejectedNoTuners.value shouldBe 1L

      mgr ! Request.Release("ch-metrics-1", "client-1")
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        val snap = metrics.registry.stats()
        val _ = snap("sessions.live").intValue() shouldBe 0
        val _ = snap("sessions.idle_grace").intValue() shouldBe 1
        snap("clients.active").intValue() shouldBe 0
      }

      val probeReuse = testKit.createTestProbe[Response.Acquire]()
      mgr ! Request.Acquire("ch-metrics-1", "client-3", probeReuse.ref)
      val _ = probeReuse.expectMessageType[Response.Attached]
      val _ = metrics.sessionsIdleGraceReused.value shouldBe 1L

      testKit.stop(mgr)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        val _ = metrics.registry.contains("tuners.capacity") shouldBe false
        val _ = metrics.registry.contains("sessions.live") shouldBe false
        metrics.registry.contains("clients.active") shouldBe false
      }
    }

    "wire RecentGopBuffer into attachClient metrics and clear it on session teardown" in {
      def tsPacket(pid: Int, payloadByte: Byte, cc: Int = 0): ByteString = {
        val arr = new Array[Byte](188)
        arr(0) = 0x47.toByte
        arr(1) = (0x40 | ((pid >> 8) & 0x1f)).toByte
        arr(2) = (pid & 0xff).toByte
        arr(3) = (0x10 | (cc & 0x0f)).toByte
        var i = 4
        while (i < 188) {
          arr(i) = payloadByte
          i += 1
        }
        ByteString.fromArrayUnsafe(arr)
      }

      val pat = tsPacket(0x0000, 0x01.toByte)
      val pmt = tsPacket(0x0100, 0x02.toByte)
      val chunk1 = tsPacket(0x0101, 0x11.toByte, cc = 0)
      val chunk2 = tsPacket(0x0101, 0x22.toByte, cc = 1)

      val gopBuffer = new app.stream.RecentGopBuffer(maxGops = 2, maxBytes = 1024 * 1024, maxDurationTicks = 405000L)
      gopBuffer.recordChunk(chunk1, firstKeyframePacketByteOffset = 0, latestVideoPts = app.stream.MpegTsTypes.OptPts(90000L))
      gopBuffer.recordChunk(chunk2, firstKeyframePacketByteOffset = -1, latestVideoPts = app.stream.MpegTsTypes.OptPts(93003L))
      val _ = gopBuffer.currentBytes should be > 0

      val headersRef = new AtomicReference(
        app.stream.MpegTsSync.CachedHeaders(
          pat = Some(pat)
        , pmt = Some(pmt)
        , videoPid = Some(0x0101)
        )
      )

      val metrics = new app.metrics.ServiceMetrics()
      val selfRef = new AtomicReference[ActorRef[Request]](null)
      val mgr = testKit.spawn(
        SessionManager(
          startRunner = { (_, self) => selfRef.set(self) }
        , totalTuners = 2
        , idleGrace = 100.millis
        , serviceMetrics = metrics
        )
      )

      val probe = testKit.createTestProbe[Response.Acquire]()
      mgr ! Request.Acquire("ch-gop-wire", "client-a", probe.ref)
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        selfRef.get() should not be null
      }

      val sessionMeta = meta("tok-gop").copy(leaseId = "lease-gop", gopBufferOpt = Some(gopBuffer))
      selfRef.get() ! Command.CheckIn("ch-gop-wire", sessionMeta, Source.single(chunk2), () => (), headersRef)
      val attached = probe.expectMessageType[Response.Attached]

      val outBytes = attached.source.runWith(Sink.fold(ByteString.empty)(_ ++ _)).futureValue
      val _ = outBytes.length shouldBe (headersRef.get().syncPrefix.length + chunk1.length + chunk2.length)
      val _ = metrics.streamGopReplayAttaches.value shouldBe 1L
      val _ = metrics.streamGopReplayBytes.value shouldBe chunk1.length.toLong

      mgr ! Request.Release("ch-gop-wire", "client-a")
      val _ = eventually(timeout(3.seconds), interval(50.millis)) {
        gopBuffer.currentBytes shouldBe 0
      }
      testKit.stop(mgr)
    }
  }

  "Tablo4thGen.Channel.createGopBuffer" should {
    val defaultStreamCfg = app.config.AppConfig.load(Map.empty).config.stream

    "return Some with 8 MiB and 405,000 ticks for default StreamConfig" in {
      val buf = Tablo4thGen.Channel.createGopBuffer(Some(defaultStreamCfg))
        .getOrElse(fail("expected RecentGopBuffer for default config"))
      val _ = buf.maxBytes shouldBe (8 * 1024 * 1024)
      buf.maxDurationTicks shouldBe 405000L
    }

    "return Some with 8 MiB and 405,000 ticks when StreamConfig is None" in {
      val buf = Tablo4thGen.Channel.createGopBuffer(None)
        .getOrElse(fail("expected RecentGopBuffer for None config"))
      val _ = buf.maxBytes shouldBe (8 * 1024 * 1024)
      buf.maxDurationTicks shouldBe 405000L
    }

    "return None when gopReplayEnabled is false" in {
      val cfg = defaultStreamCfg.copy(gopReplayEnabled = false)
      Tablo4thGen.Channel.createGopBuffer(Some(cfg)) shouldBe None
    }

    "return None when gopReplayMaxMb is 0" in {
      val cfg = defaultStreamCfg.copy(gopReplayMaxMb = 0)
      Tablo4thGen.Channel.createGopBuffer(Some(cfg)) shouldBe None
    }

    "return None when gopReplayMaxSec is 0.0" in {
      val cfg = defaultStreamCfg.copy(gopReplayMaxSec = 0.0)
      Tablo4thGen.Channel.createGopBuffer(Some(cfg)) shouldBe None
    }

    "return None when gopReplayMaxSec is NaN or Infinity" in {
      val _ = Tablo4thGen.Channel.createGopBuffer(Some(defaultStreamCfg.copy(gopReplayMaxSec = Double.NaN))) shouldBe None
      val _ = Tablo4thGen.Channel.createGopBuffer(Some(defaultStreamCfg.copy(gopReplayMaxSec = Double.PositiveInfinity))) shouldBe None
      Tablo4thGen.Channel.createGopBuffer(Some(defaultStreamCfg.copy(gopReplayMaxSec = Double.NegativeInfinity))) shouldBe None
    }
  }
}
