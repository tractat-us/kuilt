@file:OptIn(ExperimentalAtomicApi::class)

package us.tractat.kuilt.heddle

import us.tractat.kuilt.test.assertAll
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The ledger replicator's publication oracle, turned on for a test on real threads (#4128).
 *
 * A replicator on a test dispatcher checks every publication by itself and throws on a failure. On
 * a real dispatcher it checks nothing unless a test asks, and a throw on another thread could go
 * unseen anyway, so this counts instead: how many publications [node]'s ledger made from the moment
 * it was built, and how many of them were not the join of the view they replaced.
 */
internal class LedgerOracle(node: HeddleNode) {
    private val checked = AtomicLong(0L)
    private val broken = AtomicLong(0L)

    init {
        node.checkEveryLedgerPublicationForTest { isTheJoin ->
            checked.incrementAndFetch()
            if (!isTheJoin) broken.incrementAndFetch()
        }
    }

    /** How many publications were checked. */
    val publicationsChecked: Long get() = checked.load()

    /** How many checked publications were not the join of the view they replaced. */
    val publicationsNotTheJoin: Long get() = broken.load()

    /** The oracle checked at least one publication, so it was on, and none failed. */
    fun assertRanAndHeld() = assertAll(
        { assertTrue(publicationsChecked > 0, "the ledger oracle checked a publication (it was on)") },
        { assertEquals(0L, publicationsNotTheJoin, "every ledger publication was the join of the view it replaced") },
    )
}
