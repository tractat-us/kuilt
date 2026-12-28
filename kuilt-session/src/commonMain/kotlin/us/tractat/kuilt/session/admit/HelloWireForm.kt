package us.tractat.kuilt.session.admit

/**
 * Marks the constructor that builds an [AdmitMessage.Hello] field for field as it travels, with
 * nothing filled in: either version, a key or a nonce left out is `null`, and every host refuses that
 * Hello with [RejectCode.ProtocolMismatch] (#2117).
 *
 * The decoder needs those nulls, since a frame from an old build names none of them and must
 * still be read to be refused. Somebody writing a joiner does not: use the constructor that takes a
 * key and a joiner nonce, which states [ProtocolVersion.SUPPORTED].
 *
 * Opt in to stand in for a peer that is out of date or broken, as a test of a host's refusal does:
 *
 * ```kotlin
 * @OptIn(HelloWireForm::class)
 * val fromAnOldBuild = AdmitMessage.Hello(displayName = "Ada", sessionId = "s-1")
 * ```
 *
 * The opt-in level is `ERROR`, so leaving the version out by accident does not compile.
 */
@RequiresOptIn(
    message = "Leaves out the protocol versions, key or nonce unless you pass them, and every host refuses a Hello " +
        "without all of them. To build one to send, pass a non-null key and joinerNonce by name.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CONSTRUCTOR)
public annotation class HelloWireForm
