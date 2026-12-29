@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.HostMemberNotice.News
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

/**
 * A host's signed notice about one member (#4426). The golden vector is written out by hand, field by
 * field, and never derived from the encoder. Every refusal carries a control that is accepted.
 */
class HostMemberNoticeTest {
    /** The documented layout, byte for byte, for every kind of news, then the signer list. */
    @Test
    fun everyKindIsTheDocumentedBytes() = runTest {
        // wire vectors: member notice, each kind of news
        val documented = mapOf<News, String>(
            News.Left to "0001" + "01" + "0000",
            News.Expired to "0001" + "02" + "0000",
            News.Superseded(by = "cat") to "0001" + "03" + "0003" + "636174",
            News.Paused(untilEpochMillis = 0x0102030405060708) to "0001" + "04" + "0008" + "0102030405060708",
            News.Unpaused to "0001" + "05" + "0000",
        )
        // not wire vectors: made up for a test, or broken on purpose
        val rows = documented.map { (news, tail) ->
            val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
            val notice = HostMemberNotice.sign(host, "room", ADMISSION, "bob", 3, news)
            Row(news, HEAD + tail, notice, host.signed.single().toHexString())
        }
        assertAll(
            *rows.flatMap { row ->
                listOf(
                    { assertEquals(row.layout + SOLE_SIGNER_HEX, row.notice.wire.toHexString(), "${row.news}: the wire") },
                    { assertEquals(row.layout, row.signed, "${row.news}: the signer was handed the layout itself, once") },
                    { assertEquals(row.notice, HostMemberNotice.decode((row.layout + SOLE_SIGNER_HEX).hexToByteArray()), "${row.news}: the vector decodes to it") },
                )
            }.toTypedArray(),
        )
    }

    @Test
    fun aDecodedNoticeReadsBackEveryField() = runTest {
        val decoded = assertNotNull(HostMemberNotice.decode((HEAD + "0001" + "03" + "0003" + "636174" + SOLE_SIGNER_HEX).hexToByteArray()))
        assertAll(
            { assertEquals("room", decoded.roomId) },
            { assertEquals(GENERATOR_KEY, decoded.hostKey) },
            { assertEquals(ADMISSION, decoded.admission) },
            { assertEquals("bob", decoded.peerId) },
            { assertEquals(3, decoded.number) },
            { assertEquals(News.Superseded("cat"), decoded.news) },
        )
    }

    /** Each field changed to another it could hold, under the signature made for the first: it reads, and does not verify. */
    @Test
    fun everyFieldIsSigned() = runTest {
        val notice = HostMemberNotice.sign(DeviceKey.generate(), "room", ADMISSION, "bob", 3, News.Superseded("cat"))
        val changes = mapOf(
            0 to "roon".encodeToByteArray(),
            2 to countingBytes(0x11, 16),
            3 to StatementCodec.int64(8),
            4 to "bof".encodeToByteArray(),
            5 to StatementCodec.int32(4),
            7 to "caw".encodeToByteArray(),
        )
        assertEachChangeUnsigns(notice.wire, TAG, 1, 8, changes) { HostMemberNotice.decode(it)?.isSignedByHost(KeyScheme.P256) }
        // The kind, between the two that carry the same detail; and the host key, which the signer list must match.
        val left = HostMemberNotice.sign(DeviceKey.generate(), "room", ADMISSION, "bob", 3, News.Left)
        assertEachChangeUnsigns(left.wire, TAG, 1, 8, mapOf(6 to byteArrayOf(5))) { HostMemberNotice.decode(it)?.isSignedByHost(KeyScheme.P256) }
    }

    @Test
    fun aNoticeSignedByAnotherKeyDoesNotVerify() = runTest {
        val named = DeviceKey.generate()
        val forged = HostMemberNotice.sign(Impostor(named.id, DeviceKey.generate()), "room", ADMISSION, "bob", 3, News.Left)
        val honest = HostMemberNotice.sign(named, "room", ADMISSION, "bob", 3, News.Left)
        val verdicts = listOf(forged, honest).map { it.isSignedByHost(KeyScheme.P256) }
        assertAll(
            { assertEquals(named.id, forged.hostKey, "rig: the forgery names the honest host") },
            { assertEquals(listOf(false, true), verdicts, "the forgery fails, and the control verifies") },
        )
    }

    /** Bytes [HostMemberNotice.sign] could not have written. Each is the vector with one thing changed. */
    @Test
    fun whatItCouldNotHaveWrittenDoesNotDecode() {
        val left = "0001" + "01" + "0000"
        val paused = "0001" + "04" + "0008" + "0102030405060708"
        fun decodes(layout: String, signers: String = SOLE_SIGNER_HEX) = HostMemberNotice.decode((layout + signers).hexToByteArray()) != null
        val refused = mapOf(
            "kind 0" to HEAD + "0001" + "00" + "0000",
            "an unknown kind" to HEAD + "0001" + "06" + "0000",
            "no kind" to HEAD + "0000" + "0000",
            "a kind of two bytes" to HEAD + "0002" + "0101" + "0000",
            "left, with a detail" to HEAD + "0001" + "01" + "0001" + "00",
            "expired, with a detail" to HEAD + "0001" + "02" + "0001" + "00",
            "unpaused, with a detail" to HEAD + "0001" + "05" + "0001" + "00",
            "paused, with no deadline" to HEAD + "0001" + "04" + "0000",
            "superseded by text that is not UTF-8" to HEAD + "0001" + "03" + "0001" + "ff",
            "notice 0" to (HEAD + left).swap("0004" + "00000003", "0004" + "00000000"),
            "a negative notice" to (HEAD + left).swap("0004" + "00000003", "0004" + "80000003"),
            "admission 0" to (HEAD + left).swap("0008" + "0000000000000007", "0008" + "0000000000000000"),
            "a negative admission" to (HEAD + left).swap("0008" + "0000000000000007", "0008" + "8000000000000007"),
            "a run of 15 bytes" to (HEAD + left).swap("0010" + RUN_HEX, "000f" + RUN_HEX.drop(2)),
            "another version" to (HEAD + left).swap(TAG_HEX + "01", TAG_HEX + "02"),
            "another tag" to (HEAD + left).swap(TAG_HEX + "01", TAG_HEX.dropLast(2) + "66" + "01"),
        )
        assertAll(
            { assertTrue(decodes(HEAD + left), "control: left decodes") },
            { assertTrue(decodes(HEAD + paused), "control: paused decodes") },
            { assertTrue(!decodes(HEAD + left, SOLE_SIGNER_HEX + "00"), "a trailing byte") },
            { assertTrue(!decodes(HEAD + left, "0000"), "no signature") },
            { assertTrue(!decodes(HEAD + left, SOLE_SIGNER_HEX.swap(GENERATOR_COMPRESSED_HEX, OTHER_POINT_HEX)), "a signer the layout does not name") },
            *refused.map { (what, layout) -> { assertTrue(!decodes(layout), what) } }.toTypedArray(),
        )
    }

    @Test
    fun aNoticeNumberedBelowOneIsNotSigned() = runTest {
        val host = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE)
        val refusal = refusalOf { HostMemberNotice.sign(host, "room", ADMISSION, "bob", 0, News.Left) }
        val first = refusalOf { HostMemberNotice.sign(host, "room", ADMISSION, "bob", 1, News.Left) }
        assertAll(
            { assertTrue(refusal?.message.orEmpty().contains("count from 1"), "$refusal") },
            { assertNull(first, "the control: 1 is signed") },
        )
    }

    private class Row(val news: News, val layout: String, val notice: HostMemberNotice, val signed: String)

    private companion object {
        // wire vectors: member notice, up to its news
        const val TAG = "kuilt/member-notice"
        const val TAG_HEX = "6b75696c742f6d656d6265722d6e6f74696365"
        const val HEAD = "0013" + TAG_HEX + "01" + // tag, version
            "0004" + "726f6f6d" + // room id "room"
            "0021" + GENERATOR_COMPRESSED_HEX + // host key
            "0010" + RUN_HEX + // run
            "0008" + "0000000000000007" + // admission 7
            "0003" + "626f62" + // peer id "bob"
            "0004" + "00000003" // notice 3
        // not wire vectors: made up for a test, or broken on purpose
    }
}
