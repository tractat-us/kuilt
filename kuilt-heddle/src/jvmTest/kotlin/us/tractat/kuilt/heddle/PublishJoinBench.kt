package us.tractat.kuilt.heddle

import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.JsonNode
import us.tractat.kuilt.crdt.JsonValue
import us.tractat.kuilt.crdt.LWWRegister
import us.tractat.kuilt.crdt.MVRegister
import us.tractat.kuilt.crdt.ORMap
import us.tractat.kuilt.crdt.ORSet
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import java.io.File
import kotlin.test.Test

/**
 * EVIDENCE ONLY (#4128 measurement branch, never merge). What a join on publish costs at realistic
 * sizes, beside what a write already costs today. One JVM, warmed, median of batches.
 */
class PublishJoinBench {

    @Volatile private var sink: Any? = null
    private val out = StringBuilder()

    private fun log(s: String) {
        println(s)
        out.appendLine(s)
    }

    private fun measure(op: () -> Any?): Double {
        var iters = 1
        while (true) {
            val t = System.nanoTime()
            repeat(iters) { sink = op() }
            val e = System.nanoTime() - t
            if (e > 3_000_000 || iters >= (1 shl 20)) break
            iters *= 2
        }
        repeat(8) { repeat(iters) { sink = op() } }
        val samples = (0 until 15).map {
            val t = System.nanoTime()
            repeat(iters) { sink = op() }
            (System.nanoTime() - t).toDouble() / iters
        }
        return samples.sorted()[7]
    }

    private fun <S : Quilted<S>> row(name: String, cur: S, delta: S, bytes: Int, prep: (S) -> Unit = {}) {
        val next = cur.piece(delta)
        val nextTwin = cur.piece(delta)
        prep(cur); prep(next); prep(nextTwin)
        check(next == nextTwin)
        check(next.piece(cur) == next) { "$name: not idempotent on the older" }
        val write = measure { cur.piece(delta) }
        val r = linkedMapOf(
            "write = cur.piece(delta)" to write,
            "eq differing (cur==next)" to measure { cur == next },
            "eq equal, distinct instances" to measure { next == nextTwin },
            "joinWhole = cur.piece(next)" to measure { cur.piece(next) },
            "idemOlder = next.piece(cur)" to measure { next.piece(cur) },
            "idemSame = next.piece(next)" to measure { next.piece(next) },
            "deltaIntoNewer = next.piece(delta)" to measure { next.piece(delta) },
            "leqViaJoin = next.piece(cur)==next" to measure { next.piece(cur) == next },
        )
        log("### $name  (encoded ${bytes} B)")
        for ((k, v) in r) log(String.format("  %-38s %12.0f ns   %6.2fx write", k, v, v / write))
    }

    private fun <S : Quilted<S>> treeMerge(xs: List<S>): S {
        var level = xs
        while (level.size > 1) {
            level = level.chunked(2).map { if (it.size == 2) it[0].piece(it[1]) else it[0] }
        }
        return level.single()
    }

    private val reps = listOf(ReplicaId("peer-1"), ReplicaId("peer-2"), ReplicaId("peer-3"))

    private fun orSet(n: Int): ORSet<String> {
        val tiny = reps.map { ORSet.empty<String>() }.toMutableList()
        val deltas = (0 until n).map { i ->
            val k = i % reps.size
            val add = tiny[k].add(reps[k], "element-$i")
            val t = tiny[k].piece(add)
            tiny[k] = t.piece(t.remove("element-$i"))
            add.delta
        }
        return treeMerge(deltas)
    }

    private fun <V : Quilted<V>> orMap(n: Int, value: (Int, ReplicaId) -> V): ORMap<String, V> {
        val tiny = reps.map { ORMap.empty<String, V>() }.toMutableList()
        val deltas = (0 until n).map { i ->
            val k = i % reps.size
            val put = tiny[k].put(reps[k], "task-$i", value(i, reps[k]))
            val t = tiny[k].piece(put)
            tiny[k] = t.piece(t.remove("task-$i"))
            put.delta
        }
        return treeMerge(deltas)
    }

    private fun text(writer: ReplicaId, value: String) =
        JsonNode.Leaf(MVRegister.empty<JsonValue>().set(writer, JsonValue.Str(value)))

    private fun json(n: Int): JsonCrdt {
        val tiny = reps.map { JsonCrdt.empty(it) }.toMutableList()
        val deltas = (0 until n).map { i ->
            val k = i % reps.size
            val p = tiny[k].set("key-$i", text(reps[k], "value number $i, a short string"))
            val t = tiny[k].piece(p)
            tiny[k] = t.piece(t.remove("key-$i"))
            p.delta
        }
        return treeMerge(deltas).withReplica(reps[0])
    }

    private fun ledger(lanes: Int, replicas: Int, opsPerReplica: Int): EntitlementLedger {
        val topo = draft("root") { repeat(lanes) { lane("l$it", Weight.ONE) } }
        val recs = topo.lower()
        var l = EntitlementLedger.ZERO
        for (r in recs) {
            l = l.piece(l.prepare(r) ?: error("prepare"))
            l = l.piece(l.activate(r.id) ?: error("activate"))
        }
        val rs = (0 until replicas).map { ReplicaId("peer-$it") }
        rs.forEachIndexed { i, r -> l = l.piece(l.mint(MintId("m$i"), GroupId("root"), r, 1_000_000_000L)) }
        repeat(opsPerReplica) { k ->
            for (r in rs) {
                val rec = recs[(k + r.value.length) % recs.size]
                l = l.piece(l.delegate(r, rec.id, 10) ?: error("delegate"))
                l = l.piece(l.spend(r, rec.child, 5) ?: error("spend"))
            }
        }
        return l
    }

    private fun <S> size(ser: KSerializer<S>, s: S): Int = Cbor.encodeToByteArray(ser, s).size

    @Test
    fun publishJoinCost() {
        log("# PublishJoinBench  load: ${File("/proc/loadavg").takeIf { it.exists() }?.readText() ?: ProcessBuilder("uptime").start().inputStream.bufferedReader().readText().trim()}")

        // Heddle ledgers. Sim size first (the acceptance sim ends at ~1.2 kB with 4 lanes, 3 peers).
        for ((lanes, replicas, ops) in listOf(Triple(4, 3, 40), Triple(40, 3, 40), Triple(40, 30, 40), Triple(400, 30, 40))) {
            val cur = ledger(lanes, replicas, ops)
            val rec = draft("root") { repeat(lanes) { lane("l$it", Weight.ONE) } }.lower()[0]
            val r0 = ReplicaId("peer-0")
            val write = cur.delegate(r0, rec.id, 1) ?: error("w")
            row(
                "EntitlementLedger lanes=$lanes replicas=$replicas (delegate 1)",
                cur, write.delta, size(EntitlementLedger.serializer(), cur),
            ) { it.holdings(GroupId("root"), r0) }
            val schedule = (0 until 8).fold(cur) { acc, i -> acc.piece(acc.delegate(r0, draft("root") { repeat(lanes) { lane("l$it", Weight.ONE) } }.lower()[i % lanes].id, 1) ?: error("s")) }
            // An 8-grant schedule as one section: delta = join of the 8 grant deltas.
            val sectionDelta = (0 until 8).map { i -> cur.delegate(r0, draft("root") { repeat(lanes) { lane("l$it", Weight.ONE) } }.lower()[i % lanes].id, 1) ?: error("s") }
                .map { it.delta }.reduce { a, b -> a.piece(b) }
            log("  (8-grant section: schedule-state==cur.piece(sectionDelta)? ${schedule == cur.piece(sectionDelta)})")
        }

        // Warp's quilters: ORMap<TaskId, LWWRegister<…>>, ORMap<TaskId, GSet<PeerId>>, ORSet<TaskId>.
        for (n in listOf(100, 1_000, 10_000)) {
            val q = orMap(n) { i, r -> LWWRegister.empty<String>().set(r, i.toLong(), "descriptor-$i:payload-bytes") }
            val w = q.put(reps[0], "task-new", LWWRegister.empty<String>().set(reps[0], 1L, "descriptor-new"))
            row("warp queue ORMap<String,LWWRegister<String>> n=$n (put)", q, w.delta, -1)
            val g = orMap(n) { i, r -> GSet(setOf("claimant-${r.value}")) }
            val gw = g.put(reps[0], "task-new", GSet(setOf("claimant-x")))
            row("warp intent ORMap<String,GSet<String>> n=$n (put)", g, gw.delta, -1)
        }

        for (n in listOf(10_000, 100_000)) {
            val s = orSet(n)
            val w = s.add(reps[0], "fresh")
            row("ORSet<String> n=$n (add)", s, w.delta, size(ORSet.serializer(String.serializer()), s))
        }

        for (n in listOf(100, 1_000, 10_000)) {
            val d = json(n)
            val w = d.set("key-0", text(reps[0], "rewritten"))
            row("JsonCrdt keys=$n (set one key)", d, w.delta, -1)
        }

        log("# end load: ${ProcessBuilder("uptime").start().inputStream.bufferedReader().readText().trim()}")
        File("/private/tmp/claude-501/s/583464173183/scratchpad/w4128m/bench.txt").writeText(out.toString())
    }
}
