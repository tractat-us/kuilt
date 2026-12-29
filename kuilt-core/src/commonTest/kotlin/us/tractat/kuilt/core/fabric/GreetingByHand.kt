package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.fabric.connectionPair

/** The far end of a link on which a mesh has written its `Open`, and waits for [open]. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class GreetingByHand(private val scope: TestScope, val link: Connection, private val open: ByteArray, val answer: Deferred<Result<AddedLink>>) {
    /** Lets the link open, with [frames] right behind. */
    suspend fun open(vararg frames: Int) {
        link.send(open)
        send(*frames)
    }

    suspend fun send(vararg frames: Int) {
        frames.forEach { link.send(meshData(byteArrayOf(it.toByte()))) }
        scope.runCurrent()
    }

    suspend fun leave() {
        link.send(meshGoodbye())
        scope.runCurrent()
    }
}

/** A link from [peer] for each of [nonces], and all of them wait at once. Of two that tie, the lower nonce wins. */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.greeting(
    hub: Mesh,
    standing: LinkStanding,
    vararg nonces: Int,
    peer: PeerId = PeerId("a"),
): List<GreetingByHand> = nonces.map { nonce ->
    val (mine, theirs) = connectionPair()
    val (hello, open) = meshGreeting(peer, meshNonce(nonce.toByte()), standing)
    val answer = backgroundScope.async { runCatchingCancellable { hub.addLink(mine) } }
    theirs.send(hello)
    runCurrent()
    GreetingByHand(this, theirs, open, answer)
}

/** The one byte of each frame that the app gets, in order. */
internal fun TestScope.got(mesh: Mesh): List<Int> =
    mutableListOf<Int>().also { got -> backgroundScope.launch { mesh.incoming.collect { got += it.toByteArray().single().toInt() } } }
