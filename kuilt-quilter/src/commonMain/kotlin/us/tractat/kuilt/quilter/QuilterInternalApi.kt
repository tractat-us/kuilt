package us.tractat.kuilt.quilter

/**
 * Marks what a [Quilter] tells kuilt's own modules about its internals, and nothing else. **It
 * carries no stability promise for consumers.**
 *
 * `:kuilt-heddle` keeps its ledger in a [Quilter] and writes it under a lock of its own, so it
 * defers the publication to its own release ([Quilter.writeWithoutPublishing], [Quilter.publish],
 * [Quilter.current]; #4128), and its tests ask whether a thread is inside the replicator's lock
 * ([Quilter.isLockHeldByThisThread]). Kotlin's `internal` cannot cross a module boundary, so those
 * declarations are `public` in the binary and gated here instead.
 *
 * An annotated declaration may change shape or disappear in any release, patch releases included.
 * Opting in from outside kuilt means depending on that.
 *
 * ```kotlin
 * kotlin { compilerOptions { optIn.add("us.tractat.kuilt.quilter.QuilterInternalApi") } }
 * ```
 *
 * The opt-in level is `ERROR`, so using one of these without opting in does not compile. Java
 * callers do not see opt-in requirements at all, so on the JVM this is a convention, not a fence.
 */
@RequiresOptIn(
    message = "A Quilter internal shared with kuilt's own modules. No stability promise; it may change in any release.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
public annotation class QuilterInternalApi
