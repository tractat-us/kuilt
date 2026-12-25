package us.tractat.kuilt.webrtc

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacade
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacadeFactory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class WebRTCPeerLinkFactoryTest {
    @Test
    fun openAndJoinExchangeFrames() =
        runTest {
            val (hostFacFactory, joinerFacFactory) = PairedFacadeFactory.pair()
            val (hostSig, joinerSig) = PairedSignalingChannels.pair()
            val room = "test-room"

            val hostFactory =
                WebRTCPeerLinkFactory(
                    signaling = hostSig,
                    room = room,
                    iceConfig = IceConfig.NoServers,
                    facadeFactory = hostFacFactory,
                )
            val joinerFactory =
                WebRTCPeerLinkFactory(
                    signaling = joinerSig,
                    room = room,
                    iceConfig = IceConfig.NoServers,
                    facadeFactory = joinerFacFactory,
                )

            val ad =
                object : Tag {
                    override val sessionName = "host-display"
                    override val peerKey = room
                }

            coroutineScope {
                val hostLink =
                    async {
                        hostFactory.host(Pattern(sessionName = "host"))
                    }
                val joinerLink =
                    async {
                        joinerFactory.join(ad)
                    }
                val host = hostLink.await()
                val joiner = joinerLink.await()

                host.broadcast("from-host".encodeToByteArray())
                val received = joiner.incoming.first()
                assertContentEquals("from-host".encodeToByteArray(), received.toByteArray())
            }
        }

    /** The link runs on real time here, so the bound is short. A factory that did not pass it on would leave the link waiting. */
    @Test
    fun aFarEndThatNeverSaysWhoItIsEndsTheLinkAfterTheHandshakeTimeout() =
        runTest {
            val (hostFacades, joinerFacades) = PairedFacadeFactory.pair()
            val (hostSig, joinerSig) = PairedSignalingChannels.pair()
            val mute = object : RtcPeerConnectionFacadeFactory {
                override fun create(iceConfig: IceConfig, hostInitiated: Boolean): RtcPeerConnectionFacade =
                    object : RtcPeerConnectionFacade by hostFacades.create(iceConfig, hostInitiated) {
                        override suspend fun sendBytes(bytes: ByteArray) = Unit
                    }
            }
            val hosting = async { WebRTCPeerLinkFactory(hostSig, "room", IceConfig.NoServers, mute).host(Pattern("host")) }
            val joiner = WebRTCPeerLinkFactory(joinerSig, "room", IceConfig.NoServers, joinerFacades, handshakeTimeout = 50.milliseconds)
                .join(
                    object : Tag {
                        override val sessionName = "joiner"
                        override val peerKey = "room"
                    },
                )

            assertEquals<SeamState>(SeamState.Torn(CloseReason.Unreachable), joiner.state.first { it !is SeamState.Weaving })
            hosting.await().close()
        }

    /**
     * Guards #454: injecting a seeded [Random] produces a deterministic token prefix
     * on the [PeerId] assigned during [WebRTCPeerLinkFactory.weave].
     *
     * The host's [PeerId] is built from [Pattern.sessionName] + '-' + 8 random letters.
     * With a fixed seed the 8-letter suffix is deterministic; the test confirms the
     * peer-id starts with the expected prefix and has the right length.
     */
    @Test
    fun injectedRandomProducesDeterministicPeerIdToken() =
        runTest {
            val (hostFacFactory, joinerFacFactory) = PairedFacadeFactory.pair()
            val (hostSig, joinerSig) = PairedSignalingChannels.pair()
            val room = "rng-test-room"

            // Build the expected suffix using the same seeded Random.
            val seed = 42
            val expectedSuffix = buildString {
                val r = Random(seed)
                repeat(8) { append(('a' + r.nextInt(26))) }
            }

            val hostFactory =
                WebRTCPeerLinkFactory(
                    signaling = hostSig,
                    room = room,
                    iceConfig = IceConfig.NoServers,
                    facadeFactory = hostFacFactory,
                    random = Random(seed),
                )
            val joinerFactory =
                WebRTCPeerLinkFactory(
                    signaling = joinerSig,
                    room = room,
                    iceConfig = IceConfig.NoServers,
                    facadeFactory = joinerFacFactory,
                )

            val ad =
                object : Tag {
                    override val sessionName = "peer"
                    override val peerKey = room
                }

            coroutineScope {
                val hostLink = async { hostFactory.host(Pattern(sessionName = "host")) }
                val joinerLink = async { joinerFactory.join(ad) }
                val host = hostLink.await()
                joinerLink.await()

                // The host's self-id must be "host-<8 letters from seeded RNG>".
                val hostPeerId = host.selfId.value
                assertTrue(
                    hostPeerId.startsWith("host-") && hostPeerId.endsWith(expectedSuffix),
                    "Expected peer-id 'host-$expectedSuffix' but got '$hostPeerId'",
                )
            }
        }
}
