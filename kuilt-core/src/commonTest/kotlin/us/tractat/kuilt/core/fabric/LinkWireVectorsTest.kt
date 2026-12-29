package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

/**
 * The bytes of the greeting and of a paced link, frame by frame. The hex was written by hand from
 * `docs/architecture/link-layer.md` and `docs/tcp-wire.md`, and never by the code it checks.
 */
class LinkWireVectorsTest {
    // wire vectors: the Hello and the Open of a link
    private val nonce = "000102030405060708090a0b0c0d0e0f"
    private val end = OwnEnd(LinkWindow.DEFAULT, largestFrame = 0x0100_0000, ReplaceableSettings(nonce.hexToByteArray(), STANDING))

    private val hellos = mapOf(
        emptySet<LinkFeature>() to "6b75696c0100000005616c696365",
        setOf(Paced) to "6b75696c0100010005616c696365",
        setOf(Replaceable) to "6b75696c0100020005616c696365",
        setOf(Paced, Replaceable) to "6b75696c0100030005616c696365",
    )

    /** `11`, then the window and the largest frame, then the nonce, the number of the link that this end has or lost last, and whether it trusts none. */
    private val opens = mapOf(
        setOf(Paced) to "110004000001000000",
        setOf(Replaceable) to "11${nonce}000000010000000201",
        setOf(Paced, Replaceable) to "110004000001000000${nonce}000000010000000201",
    )
    // not wire vectors: made up for a test, or broken on purpose

    private fun hello(flags: Int) = LinkHello(PeerId("alice"), flags)
    private fun agreed(on: Set<LinkFeature>) = AgreedFeatures(LinkHello(PeerId("alice"), on), LinkHello(PeerId("bob"), on))

    @Test
    fun everyFeatureHasABitOfItsOwn() {
        // No `else`: a new feature does not compile here until it has said its bit.
        fun bitOf(feature: LinkFeature) = when (feature) {
            Paced -> 0x0001
            Replaceable -> 0x0002
        }
        assertEquals(listOf(0x0001, 0x0002), linkFeatures.map { it.bit })
        assertEquals(linkFeatures.map(::bitOf), linkFeatures.map { it.bit })
    }

    @Test
    fun aHelloCarriesWhatItsSenderOffers() = assertAll(
        *hellos.map { (offers, hex) ->
            {
                val said = LinkHello(PeerId("alice"), offers)
                assertEquals(hex, Hello.encode(said).toHexString(), "$offers")
                assertEquals(said, Hello.read(hex.hexToByteArray()), "$offers")
            }
        }.toTypedArray(),
        { assertContentEquals(hellos.getValue(emptySet()).hexToByteArray(), Hello.encode(PeerId("alice")), "TCP's own Hello") },
    )

    @Test
    fun aFlagThisBuildDoesNotKnowTurnsNothingOn() {
        // wire vectors: a Hello with flags of a later build
        val theirs = Hello.read("6b75696c01fffd0005616c696365".hexToByteArray())
        // not wire vectors: made up for a test, or broken on purpose
        assertAll(
            { assertEquals(0xfffd, theirs.flags, "rig: every flag but REPLACEABLE") },
            { assertEquals(listOf<LinkFeature>(Paced), AgreedFeatures(hello(0x0003), theirs).features) },
            { assertEquals(emptyList(), AgreedFeatures(hello(0x0003), hello(0x8000)).features) },
        )
    }

    @Test
    fun anOpenCarriesTheSettingsOfWhatIsOnLowestBitFirst() = assertAll(
        *opens.map { (on, hex) ->
            {
                assertEquals(hex, agreed(on).open(end)?.toHexString(), "$on")
                val read = agreed(on).read(hex.hexToByteArray())
                assertEquals(on, read.keys)
                read[Paced]?.let { assertEquals(PacedSettings(LinkWindow.DEFAULT, 16 * 1024 * 1024), Paced.settings.read(it)) }
                read[Replaceable]?.let { bytes ->
                    val settings = Replaceable.settings.read(bytes)
                    assertEquals(nonce, settings.nonce.toHexString())
                    assertEquals(STANDING, settings.standing)
                }
                Unit
            }
        }.toTypedArray(),
        { assertNull(agreed(emptySet()).open(end), "no Open with no feature on") },
    )

    @Test
    fun anOpenOfAnyOtherLengthOrWithABadSettingIsRefused() {
        val both = agreed(setOf(Paced, Replaceable))
        val whole = opens.getValue(setOf(Paced, Replaceable))
        val bad = mapOf(
            "" to "starts with",
            "120004000001000000" to "starts with 12",
            "11000400000100000000" to "10 bytes",
            "1100040000" to "5 bytes",
            whole.dropLast(2) to "33 bytes",
            whole + "00" to "35 bytes",
            opens.getValue(setOf(Paced)) to "9 bytes",
            whole.replaceRange(2, 10, "0000ffff") to "PACED",
            whole.replaceRange(10, 18, "00000008") to "PACED",
            whole.replaceRange(50, 52, "80") to "REPLACEABLE",
            whole.dropLast(2) + "02" to "REPLACEABLE",
        )
        assertAll(
            { assertEquals(34, both.read(whole.hexToByteArray()).values.sumOf { it.size } + 1, "rig") },
            *bad.map { (hex, says) ->
                {
                    val refusal = assertFailsWith<LinkOpenFormatException>(hex) { both.read(hex.hexToByteArray()) }
                    assertTrue(says in refusal.message.orEmpty(), "$hex: ${refusal.message}")
                }
            }.toTypedArray(),
        )
    }

    @Test
    fun aSizeOfTwoGigabytesOrMoreIsReadAsAVeryLargeOne() =
        assertEquals(PacedSettings(LinkWindow(Int.MAX_VALUE), Int.MAX_VALUE), Paced.settings.read("ffffffff80000000".hexToByteArray()))

    /** A nonce is an identity: one of another width is refused where it is made, and never cut to fit. */
    @Test
    fun aNonceOfAnotherWidthIsRefused() = listOf(0, 15, 17).forEach { width ->
        assertFailsWith<IllegalArgumentException>("$width") { ReplaceableSettings(ByteArray(width), TRUSTING) }
    }

    @Test
    fun aPacedLinksFrames() {
        val frame = "aabbcc".hexToByteArray()
        // wire vectors: the frames of a paced link
        assertAll(
            { assertEquals("12aabbcc", PacedFrame.piece(frame, 0, 3).toHexString(), "Data") },
            { assertEquals("12", PacedFrame.piece(ByteArray(0), 0, 0).toHexString(), "an empty message") },
            { assertEquals("14aabb", PacedFrame.piece(frame, 0, 2).toHexString(), "More") },
            { assertEquals("130000000100000002", PacedFrame.report(0x1_0000_0002).toHexString(), "Report") },
            { assertEquals(PacedFrame.Report(0x1_0000_0002), PacedFrame.decode("130000000100000002".hexToByteArray())) },
            { assertEquals(true, assertIs<PacedFrame.Piece>(PacedFrame.decode("14aabb".hexToByteArray())).more) },
            { assertEquals(false, assertIs<PacedFrame.Piece>(PacedFrame.decode("12aabb".hexToByteArray())).more) },
        )
        // end of wire vectors
    }

    // wire vectors: the frames of a mesh link
    /** The first frames of a link of a mesh, the hub's end. Its Hello offers both features, and the mesh's own byte is in the piece. */
    @Test
    fun aMeshLinksFrames() = assertAll(
        { assertEquals(hellos.getValue(setOf(Paced, Replaceable)), meshGreeting(PeerId("alice"), nonce.hexToByteArray(), STANDING)[0].toHexString()) },
        { assertEquals(opens.getValue(setOf(Paced, Replaceable)), meshGreeting(PeerId("alice"), nonce.hexToByteArray(), STANDING)[1].toHexString()) },
        { assertEquals("1202aabbcc", meshData("aabbcc".hexToByteArray()).toHexString(), "Data") },
        { assertEquals("1203", meshGoodbye().toHexString(), "Goodbye") },
    )
    // not wire vectors: made up for a test, or broken on purpose

    /** What a mesh really puts on a link, and not what a far end played by hand would. */
    @Test
    fun aMeshPutsTheseFramesOnTheLink(): TestResult = runTest {
        val (mine, theirs) = connectionPair()
        val sent = mutableListOf<String>()
        backgroundScope.launch { theirs.incoming.collect { sent += it.toHexString() } }
        theirs.greetMesh(PeerId("bob"), ByteArray(16) { 0x7F })
        val mesh = hubMesh(LinkMemory(PeerId("alice")), emptyList(), StandardTestDispatcher(testScheduler), Always(nonce.hexToByteArray()))
        // One link that came and went, whose number was the one before.
        val (before, theirsBefore) = connectionPair()
        theirsBefore.greetMesh(PeerId("bob"), ByteArray(16) { 0x7F }, LinkStanding(STANDING.number - 1, trustsNoLink = true))
        mesh.addLink(before)
        theirsBefore.close()
        testScheduler.runCurrent()
        mesh.addLink(mine)
        mesh.broadcast("aabbcc".hexToByteArray())
        testScheduler.runCurrent()
        val both = setOf(Paced, Replaceable)
        assertEquals(listOf(hellos.getValue(both), opens.getValue(both), "1202aabbcc"), sent)
    }

    private companion object {
        /** This end has lost the link of that number. */
        val STANDING = LinkStanding(number = 0x1_0000_0002, trustsNoLink = true)
    }
}
