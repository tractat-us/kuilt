package us.tractat.kuilt.session.admit

import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.VersionRange

/**
 * A [AdmitMessage.Hello] that names a device key, a joiner nonce and a version range, none of them
 * optional any more: what admission holds once the host's gate has let a Hello through (#3210).
 *
 * The Hello's fields are nullable on the wire only so an older Hello decodes and can be refused.
 * Every step past the gate needs them, so the gate produces this type once rather than each step
 * re-checking the Hello.
 */
internal class KeyedHello(
    val hello: AdmitMessage.Hello,
    val key: DidKey,
    val joinerNonce: ByteArray,
    val versions: VersionRange,
)

/** This Hello as a [KeyedHello], or `null` when it is missing its key, its joiner nonce or a [range][AdmitMessage.Hello.versions]. */
internal fun AdmitMessage.Hello.keyed(): KeyedHello? {
    val key = key ?: return null
    val joinerNonce = joinerNonce ?: return null
    val versions = versions ?: return null
    return KeyedHello(this, key, joinerNonce, versions)
}
