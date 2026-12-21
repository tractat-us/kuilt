package us.tractat.kuilt.nw

/**
 * Marks what `:kuilt-nw` shares with kuilt's own socket binding of the same protocol, and nothing
 * else. **It carries no stability promise for consumers.**
 *
 * The TLS pre-shared key is derived here ([NwPsk]), and the link that uses it on the JVM and Android
 * lives in `:kuilt-nw-sockets`, so that Apple-only consumers do not carry a TLS library. That binding
 * also builds an [NwLoom] that closes it, and an [NwPeerDiscoverySource] over its own browser. Kotlin's `internal` cannot cross a module boundary, so those
 * declarations are `public` in the binary and gated here instead. An app never needs them: it passes a
 * room key to a factory, or its own [NwApi] to [NwLoom]'s other constructor.
 *
 * An annotated declaration may change shape or disappear in any release, patch releases included.
 * The opt-in level is `ERROR`, so using one without opting in does not compile. Java callers do not
 * see opt-in requirements, so on the JVM this is a convention and not a fence.
 */
@RequiresOptIn(
    message = "Shared between kuilt's own nearby bindings. No stability promise; it may change in any release.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.CONSTRUCTOR)
public annotation class NwInternalApi
