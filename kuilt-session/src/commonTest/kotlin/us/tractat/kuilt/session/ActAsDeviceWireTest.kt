@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

// not wire vectors: every frame of an admission holds the protocol version, which moves. Its parts are vectors in ChallengeTest, AdmissionProofTest, GrantTest and HostWelcomeV3Test

/**
 * A room acting as the device itself, [ActAs.Device], puts on the wire exactly what every room did
 * before `ActAs` existed.
 *
 * [MAINS_FRAMES] is every frame one host and one joiner sent through an admission on `main` at
 * `b02809e410`, the commit before `ActAs`, captured with [deviceRoundTripFrames] over eight runs and
 * masked with [maskRandomBytes]: a `..` is a byte that differed between runs, drawn from the platform's
 * random source (the nonces, the pass's id, and the signatures over them). Every other byte was the
 * same in all eight, and must be the same here.
 *
 * Four frames have moved since, on purpose. The Hello's `protocolVersion` (after `…56657273696f6e`) was
 * `09` on `main` then, `0a` once the election priority took `ProtocolVersion` to 10 (#3951), `0b` once a
 * persona could join (personas Task 5.2), `0c` once a host proved its persona in the Welcome
 * (personas Task 5.3), `0d` once that Welcome's signature covered what travels beside it
 * (personas Task 5.5), `0e` once a hub link carried a persona's graph (personas Task 7.2), `0f` once
 * a hub could tell a persona dialer to back off (Task 7.2, part two), `10` once a hub room could
 * present its chosen id (#3954): changes to the hub's wire, not to this exchange. It is `11` since
 * version 1 of the challenge, the proof and the device proof was dropped (personas Task 10.1), which
 * changes none of these frames but that byte, and `12` since a host signs every roster entry (#4123),
 * which these frames, one joiner and its host, carry none of, and `13` since an agent can show a
 * delegation beside its proof (#4261), which a device never does, and `14` since a host signs every
 * statement it makes about a member (#4425), `15` since bonded paths greet and number their
 * frames (#4518), `16` since a `:kuilt-nw` hello says how many peers its sender has dropped (#4372), `17` since a mesh link opens with the
 * shared greeting, `1818` since a WebRTC link does, `1819` since a joiner states a range, `181a` since a TCP link between two
 * peers offers to be paced, `181b` since a WebSocket link between two peers opens with a Hello (#4565), `181c` since shared data can be read across versions (#4572), `181d` since a list keeps the place of what it threw away (#4750), `181e` since a relayed message is a byte string (#2747), `181f` since a `ByteArray` in shared data or in an action is one, `1820` since a room's heartbeats get through a gossip overlay (#4853), `1821` since a mesh chooses between two links by what each end trusts (#4572), `1822` since a Raft voter names its leader (#4899), `1823` since a link of the Apple mesh opens as every other does (#4572), `1824` since a link over Nearby does, `1825` since a Raft message says what its reader has to know (#4572), and `1826` since a Raft leader says that it is too old for its log. In CBOR a number from 24 on takes two bytes.
 * Since that range the Hello also ends with `oldestVersion` (`…56657273696f6e1819`, then `181c`, `181d`, `181e`, `181f`, `1820` and `1821` since those same steps, still `1821` up to `1824`, `1825` and `1826` since the messages of Raft changed), and the challenge is version 3 and ends with two fields more: the joiner's range as the host heard it, then the
 * host's own.
 * Version 11 also challenges a current joiner
 * with a version-2 challenge, and has it answer with a version-2 proof: the proof's version byte is `02`, and each has the fields
 * version 2 adds, absent here, since this host and joiner act as devices and the joiner's Hello named no
 * room. Version 12 signs the direct Welcome: it ends with `hostWelcome`, a `kuilt/welcome` statement
 * whose two personas are empty and whose signer list holds the host's one signature. Version 13 signs
 * that statement as its version 2, which adds the membership id, an empty return kind and previous
 * peer id, and the SHA-256 of the pass beside it, all drawn from random bytes but the two empties. Version 20
 * signs it as its version 3: the membership id gives way to an admission, the host session's random id
 * and the number `1`, and the count of admissions, the list of live members and the host's display name
 * and session id follow the pass. The frame's own `membership` field is gone, and so is the fifth frame,
 * the host's intro, which that signed Welcome replaces. It carries no persona statements, since this host
 * acts as its device. The joiner's frames of the version-10 build are kept as
 * `PersonaAdmissionTest`'s recording, which a current host refuses.
 */
class ActAsDeviceWireTest {
    private val clock = { Instant.fromEpochMilliseconds(1_000L) }

    @Test
    fun actAsDeviceIsTodaysBehaviour() = runTest {
        val sent = deviceRoundTripFrames { loom, scope ->
            SeamHostRoomFactory(loom, scope.backgroundScope, clock, fakeKeyStore(40), actAs = { ActAs.Device }) to
                SeamRoomFactory(loom, scope.backgroundScope, clock, fakeKeyStore(41), actAs = { ActAs.Device }, deviceId = { "phone-41" })
        }
        assertEquals(MAINS_FRAMES.size, sent.size, "the same frames in number: ${sent.joinToString("\n")}")
        assertAll(
            *MAINS_FRAMES.zip(sent).mapIndexed { i, (expected, actual) ->
                {
                    assertEquals(expected.length, actual.length, "frame $i is the same length")
                    assertTrue(
                        expected.indices.all { at -> expected[at] == '.' || expected[at] == actual[at] },
                        "frame $i matches main's byte for byte outside its random bytes:\n main: $expected\n here: $actual",
                    )
                }
            }.toTypedArray(),
        )
    }

    private companion object {
        val MAINS_FRAMES: List<String> = listOf(
            "joiner " +
                "619f6568656c6c6fbf6b646973706c61794e616d6563426f626973657373696f6e496466706565722d32686465766963" +
                "6549646870686f6e652d34316f70726f746f636f6c56657273696f6e1826636b657978396469643a6b65793a7a446e6165" +
                "5478666e44345646594c4d634359695a413338784452316b4859336d457474376b6f6b3946525568433937586b6a6f69" +
                "6e65724e6f6e636550................................" +
                "6d6f6c6465737456657273696f6e1826ffff",
            "host>peer-2 " +
                "619f696368616c6c656e6765bf6973746174656d656e7458cc000f6b75696c742f6368616c6c656e676503002102f50d" +
                "04496125a058f536333a4afebdc461a766e617d3e11b133bb7a12e1977ec0009726f6f6d2d776972650006706565722d" +
                "310006706565722d320010................................0010................................000000" +
                "00" + "00080000002600000026" + "00080000002600000026" +
                ".............................................................................................." +
                "..................................ffff",
            "joiner>peer-1 " +
                "619f6570726f6f66bf6973746174656d656e7458b400116b75696c742f61646d69742d70726f6f66020009726f6f6d2d" +
                "77697265002102f50d04496125a058f536333a4afebdc461a766e617d3e11b133bb7a12e1977ec0006706565722d3100" +
                "06706565722d32000870686f6e652d34310010................................000000000000.............." +
                "................................................................................................" +
                "..................ffff",
            "host>peer-2 " +
                "619f6777656c636f6d65bf6e61737369676e656450656572496466706565722d326b646973706c61794e616d6563426f" +
                "626973657373696f6e496466706565722d32636b657978396469643a6b65793a7a446e61655478666e44345646594c4d" +
                "634359695a413338784452316b4859336d457474376b6f6b3946525568433937586864657669636549646870686f6e65" +
                "2d343166726f6f6d496469726f6f6d2d7769726567616e737765727350................................656772" +
                "616e7458c8000b6b75696c742f6772616e7401002102f50d04496125a058f536333a4afebdc461a766e617d3e11b133b" +
                "b7a12e1977ec00210234708b10c111dc3e7c56b72e0fbfe0791d29db1d89a6d80a00521cc86504fbb2000a01726f6f6d" +
                "2d77697265000800000000000003e8000800000000005269a80010................................0000......" +
                "................................................................................................" +
                "..........................6b686f737457656c636f6d6559014c000d6b75696c742f77656c636f6d65030009726f" +
                "6f6d2d77697265002102f50d04496125a058f536333a4afebdc461a766e617d3e11b133bb7a12e1977ec00210234708b" +
                "10c111dc3e7c56b72e0fbfe0791d29db1d89a6d80a00521cc86504fbb2000000000010.........................." +
                "......0010................................0010................................000800000000000000" +
                "01000000000020................................................................000800000000000000" +
                "0100000005416c6963650006706565722d31000102f50d04496125a058f536333a4afebdc461a766e617d3e11b133bb7" +
                "a12e1977ec010040................................................................................" +
                "................................................ffff",
        )
    }
}
