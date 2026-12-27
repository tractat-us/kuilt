package us.tractat.kuilt.core

/**
 * Marks a declaration of `:kuilt-core` that kuilt's own modules share and a consumer should not reach for.
 * **It carries no stability promise for consumers.**
 *
 * Kotlin's `internal` cannot cross a module boundary, so the declaration is `public` in the binary and gated
 * here instead. It may change shape or disappear in any release, patch releases included.
 *
 * ```kotlin
 * kotlin { compilerOptions { optIn.add("us.tractat.kuilt.core.CoreInternalApi") } }
 * ```
 *
 * The opt-in level is `ERROR`, so using one of these without opting in does not compile. Java callers do not
 * see opt-in requirements at all, so on the JVM this is a convention, not a fence.
 */
@RequiresOptIn(
    message = "Shared between kuilt's own modules. No stability promise; it may change in any release.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
public annotation class CoreInternalApi
