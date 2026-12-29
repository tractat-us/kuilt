@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.HyperLogLog
import us.tractat.kuilt.crdt.LWWMap
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Absolute cross-target pins for the anti-entropy root of concrete states (#1955).
 *
 * [Fnv1a64GoldenVectorTest] pins the hash; this pins the *encoding underneath it*. Two replicas
 * on different targets must compute the same root for the same state, or every round reports
 * false divergence and ships full state forever — self-consistent per target, broken across
 * them, and silent. `commonTest` runs on JVM, Android, iOS, macOS and wasmJs, so these constants
 * hold all of them to one answer.
 *
 * **This file keeps a hand-written mirror of `Quilter.stateRoot()` on purpose — it is the only one
 * left, and being a second opinion is its whole job** (#2015). The sibling digest suites used to
 * carry their own copies; they now read the production value through `stateRootForTest()`, which
 * means nothing outside this file would notice `stateRoot()`'s input changing. So the constants
 * are asserted twice over: once against [rootOf] (an independent expression, which is what makes
 * them a real pin) and once against the production function itself
 * ([productionRootAgreesWithThePinnedVectors]). Drop the second and another `stateRoot()` sails
 * through the whole module green.
 *
 * Sibling: `CanonicalGoldenVectorTest` in `:kuilt-crdt`, which pins the encodings themselves.
 */
class QuilterStateRootGoldenVectorTest {

    // wire vectors: the root of a state
    private val gsetSer = GSet.serializer(String.serializer())
    private val lwwSer = LWWMap.serializer(String.serializer(), String.serializer())
    private val replica = ReplicaId("r0")

    /** The pinned root of [gsetVector]. Before protocol 28 a root covered a made-up message too: 7735748833887396671. */
    private val gsetRoot = -1451847271491029701L

    /** The pinned root of [lwwVector]. Before protocol 28: -963716450929596136. */
    private val lwwRoot = 5284333407861508504L

    /** The pinned root of [sketchVector], whose registers are a byte string. */
    private val sketchRoot = 2771033808684732155L

    private val gsetVector = GSet.of("alpha", "beta", "gamma")

    private val lwwVector = LWWMap.empty<String, String>()
        .piece { it.set(replica, 1L, "k1", "v1") }
        .piece { it.set(replica, 2L, "k2", "v2") }

    private val sketchVector = HyperLogLog.empty(precision = 4).let { it.piece(it.add("ada")) }
    // end of wire vectors

    /** Mirrors `Quilter.stateRoot()`: the state's own bytes, and nothing around them. */
    private fun <S> rootOf(ser: KSerializer<S>, state: S): Long = fnv1a64(byteStrings.encodeToByteArray(ser, state))

    /** A [Quilter]'s default, said again here. */
    private val byteStrings = Cbor { alwaysUseByteString = true }

    /** A [Quilter] parked on [initial] — never ticked, so it exists only to be asked for its root. */
    private fun <S : Quilted<S>> quilterOn(
        ser: KSerializer<S>,
        initial: S,
        scope: CoroutineScope,
    ) = Quilter(
        replica = replica,
        seam = FakeSeam(selfId = PeerId("self"), initialPeers = setOf(PeerId("self"))),
        initial = initial,
        stateSerializer = ser,
        scope = scope,
        config = QuilterConfig(expectVirtualTime = true, fullStateRetryLimit = 0),
        random = Random(11),
        clock = virtualClock(scope),
    )

    @Test
    fun pinnedStateRoots() {
        assertAll(
            { assertEquals(gsetRoot, rootOf(gsetSer, gsetVector), "GSet(alpha, beta, gamma)") },
            { assertEquals(lwwRoot, rootOf(lwwSer, lwwVector), "LWWMap{k1=v1, k2=v2} written by r0") },
            { assertEquals(sketchRoot, rootOf(HyperLogLog.serializer(), sketchVector), "HyperLogLog(ada)") },
        )
    }

    /**
     * The same constants, straight out of `Quilter.stateRoot()`. Without this the vectors above pin
     * only [rootOf], and every other assertion about a root in the module now compares production
     * against production — so a `stateRoot()` that hashed something more than the state would be
     * invisible everywhere.
     */
    @Test
    fun productionRootAgreesWithThePinnedVectors() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val gsetQuilter = quilterOn(gsetSer, gsetVector, backgroundScope)
            val lwwQuilter = quilterOn(lwwSer, lwwVector, backgroundScope)
            val sketchQuilter = quilterOn(HyperLogLog.serializer(), sketchVector, backgroundScope)
            testScheduler.runCurrent()

            assertAll(
                { assertEquals(sketchRoot, sketchQuilter.stateRootForTest(), "HyperLogLog(ada)") },
                { assertEquals(gsetRoot, gsetQuilter.stateRootForTest(), "GSet(alpha, beta, gamma)") },
                { assertEquals(lwwRoot, lwwQuilter.stateRootForTest(), "LWWMap{k1=v1, k2=v2} written by r0") },
            )
        }

    @Test
    fun insertionOrderDoesNotChangeTheRoot() {
        // The point of the canonical serializers: a set built in a different order must encode
        // identically, so two converged replicas agree regardless of how they got there.
        assertEquals(
            rootOf(gsetSer, GSet.of("alpha", "beta", "gamma")),
            rootOf(gsetSer, GSet.of("gamma", "alpha", "beta")),
            "root must not depend on insertion order",
        )
    }
}
