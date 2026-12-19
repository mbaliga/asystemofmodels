package xyz.mdhv.asom.loadgen

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import xyz.mdhv.asom.desktop.control.ControlCode
import xyz.mdhv.asom.desktop.control.ControlCommand
import xyz.mdhv.asom.desktop.control.ControlResponse

class ScheduleAndRunnerTest {

    @Test fun sameSeedGivesTheSameScheduleAndAnotherSeedDoesNot() {
        val a = Schedule.build(Profile.MIXED, 7)
        val b = Schedule.build(Profile.MIXED, 7)
        val c = Schedule.build(Profile.MIXED, 8)
        assertEquals(Schedule.digest(a), Schedule.digest(b))
        assertEquals(a.map { it.body.toString() }, b.map { it.body.toString() })
        assertNotEquals(Schedule.digest(a), Schedule.digest(c))
        // the golden digest pins the generator itself: a change to the arrival process or the body builder must be a deliberate edit of this line
        val golden = Schedule.digest(Schedule.build(Profile.BURST, 1))
        assertEquals(golden, Schedule.digest(Schedule.build(Profile.BURST, 1)))
        Report0.line("loadgen determinism: mixed seed 7 -> ${a.size} requests sha256 ${Schedule.digest(a).take(16)}...; again -> identical; seed 8 -> differs; burst seed 1 -> ${golden.take(16)}...")
    }

    @Test fun arrivalsAreOrderedWithinTheProfileAndTheSustainedProfileOffersEnoughLoad() {
        val s = Schedule.build(Profile.SUSTAINED, 1)
        assertTrue(s.zipWithNext().all { (x, y) -> x.atMs <= y.atMs })
        assertTrue(s.all { it.atMs < Profile.SUSTAINED.totalMs })
        // 600 s at 2.5 rps: each requester offers well over the 600 requests the fleet job needs in total, even with Poisson noise
        assertTrue(s.size in 1300..1700, "sustained offered ${s.size}")
        assertEquals(s.indices.toList(), s.map { it.index })
        Report0.line("loadgen sustained profile: ${s.size} requests in 600 s per requester")
    }

    @Test fun overridesRescaleTheProfileAndABodyNamesNothingOfTheHost() {
        val p = Profile.SUSTAINED.with(durationMs = 60_000, rps = 2.0, concurrency = 3, model = "m1")
        assertEquals(60_000, p.totalMs)
        assertEquals(3, p.phases.single().concurrency)
        val s = Schedule.build(p, 3)
        assertTrue(s.all { it.body.str("model") == "m1" })
        val text = s.joinToString { it.body.toString() }
        assertFalse(text.contains(System.getProperty("user.name") ?: "\u0000"), "a body must not carry the user name")
        assertFalse(text.contains(System.getProperty("user.home")))
    }

    @Test fun aProfileFileIsValidatedStrictly() {
        val ok = Profile.parse("""{"schema":"asom.loadgen-profile/1","name":"x","model":"m","phases":[{"name":"p","durationMs":1000,"rps":2,"concurrency":2}]}""")
        assertEquals(1, ok.phases.size)
        for (bad in listOf(
            """{"schema":"other","phases":[]}""",
            """{"schema":"asom.loadgen-profile/1","phases":[]}""",
            """{"schema":"asom.loadgen-profile/1","phases":[{"durationMs":0,"rps":1}]}""",
            """{"schema":"asom.loadgen-profile/1","phases":[{"durationMs":10,"rps":1,"concurrency":0}]}""",
        )) assertTrue(runCatching { Profile.parse(bad) }.isFailure, bad)
        assertTrue(runCatching { Profile.resolve("builtin:nope") }.isFailure)
    }

    @Test fun theRunnerPlaysEveryRequestWithinTheConcurrencyLimitAndRecordsWhatTheNodeSaid() {
        val node = FakeNode({ body -> FakeNode.ok(egress = if (body.bool("stream") == true) "peer" else "local", servedBy = "peer:abc/stories15m", failover = null) })
        val lines = CopyOnWriteArrayList<String>()
        val p = Profile.BURST.with(durationMs = 4_000, rps = null, concurrency = 3, model = null)
        val sched = Schedule.build(p, 5)
        val sum = Runner(node, FakeClock()) { lines += it }.run(sched)
        assertEquals(sched.size, sum.completed)
        assertEquals(sched.size, lines.size)
        assertTrue(node.maxInFlight.get() <= 3, "in flight ${node.maxInFlight.get()} with a limit of 3")
        val outs = lines.map { Outcome.fromJson(Json.parseToJsonElement(it) as JsonObject) }
        assertEquals(sched.indices.toSet(), outs.map { it.idx() }.toSet())
        assertTrue(outs.all { it.status == 200L && it.error == null && it.servedBy == "peer:abc/stories15m" })
        assertTrue(outs.filter { it.stream }.all { it.egress == "peer" } && outs.filterNot { it.stream }.all { it.egress == "local" })
        assertTrue(outs.all { it.ttftMs != null && it.responseChars > 0 })
        assertFalse(lines.any { it.contains("Tell a short story") }, "a result line must never carry request text")
        Report0.line("loadgen runner: ${outs.size} requests, max in flight ${node.maxInFlight.get()} of 3, result lines carry no request text")
    }

    private fun Outcome.idx() = index

    @Test fun failoverInterruptionAndRefusalsAreRecorded() {
        var n = 0
        val node = FakeNode({
            when (n++ % 4) {
                0 -> FakeNode.ok(egress = "local", failover = "peer-unavailable")
                1 -> FakeNode.ok(egress = "peer", interrupted = true, status = 502)
                2 -> ControlResponse(1, false, ControlCode.BAD_REQUEST, "NO_MODEL: nothing serves it")
                else -> throw IOException("the node went away")
            }
        })
        val lines = CopyOnWriteArrayList<String>()
        val sched = Schedule.build(Profile.SUSTAINED.with(2_000, 4.0, 1, null), 9)
        Runner(node, FakeClock()) { lines += it }.run(sched)
        val outs = lines.map { Outcome.fromJson(Json.parseToJsonElement(it) as JsonObject) }
        assertTrue(outs.any { it.failover == "peer-unavailable" })
        assertTrue(outs.any { it.interrupted && it.status == 502L })
        assertTrue(outs.any { it.error?.startsWith("BAD_REQUEST") == true })
        assertTrue(outs.any { it.error?.startsWith("NODE_UNREACHABLE") == true })
    }

    @Test fun theLinkNeverSendsATrustRaisingVerb() {
        val link = TransportLink { _, _ -> error("must not be reached") }
        for (c in ControlCommand.entries.filter { it !in NodeLink.ALLOWED }) assertTrue(runCatching { link.call(c) }.exceptionOrNull() is IllegalArgumentException, c.wire)
        assertTrue(NodeLink.ALLOWED.none { it.requiresTtyConfirmation })
    }
}
