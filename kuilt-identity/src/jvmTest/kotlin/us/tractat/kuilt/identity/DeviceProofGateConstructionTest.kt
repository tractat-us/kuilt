package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import java.io.File
import kotlin.reflect.KFunction
import kotlin.reflect.KVisibility
import kotlin.reflect.full.companionObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The **absent** column of `DeviceProofGateCacheMatrixTest`: no public path builds a
 * [DeviceProofGate] without the host's [PersonaCache] (#4070). A gate that gave itself an empty cache
 * proved a revoked device withholding its revocation as its persona, whatever the host had heard, so
 * the cache is required, not defaulted and not nullable.
 *
 * Two readings, because each is blind where the other sees:
 * - Kotlin reflection on the gate's own constructors and its companion, whatever the companion is
 *   named. It sees a defaulted or nullable cache parameter and a suspend factory, which Java
 *   reflection does not: a default compiles to a synthetic constructor that still takes the cache,
 *   and a suspend function returns `Object` on the JVM.
 * - Every module's committed ABI dumps, for a builder anywhere else: a top-level or extension
 *   function, here or in another module. The JVM dump names a default by its synthetic
 *   `$default`/`DefaultConstructorMarker` form; the klib dump keeps a suspend function's return
 *   type. A suspend factory in a JVM-only module is erased in the one dump it has, so it is the
 *   case neither reading sees. The dumps are declared inputs of `deviceProofGateConstruction`, the
 *   task that runs this class alone (`build.gradle.kts`, #4132), so another module's new builder
 *   re-runs it rather than being served from the cache, and no other identity test re-runs with it.
 */
class DeviceProofGateConstructionTest {
    @Test
    fun everyBuilderOfAGateTakesARequiredPersonaCache() {
        val gate = DeviceProofGate::class
        val constructors = gate.constructors.filter { it.visibility == KVisibility.PUBLIC }
        val factories = listOfNotNull(gate.companionObject).flatMap { it.members }.filterIsInstance<KFunction<*>>()
            .filter { it.visibility == KVisibility.PUBLIC && it.returnType.classifier == gate }
        val builders = constructors + factories
        fun KFunction<*>.caches() = parameters.filter { it.type.classifier == PersonaCache::class }
        val cacheless = builders.filter { it.caches().isEmpty() }
        val optional = builders.filter { builder -> builder.caches().any { it.isOptional || it.type.isMarkedNullable } }
        assertAll(
            { assertTrue(constructors.isNotEmpty(), "the rig: the gate has a public constructor to read") },
            { assertEquals(emptyList(), cacheless.map { it.toString() }, "builds a gate without the host's persona cache") },
            { assertEquals(emptyList(), optional.map { it.toString() }, "builds a gate with a defaulted or nullable persona cache") },
        )
    }

    @Test
    fun noPublishedDeclarationBuildsAGateWithoutAPersonaCache() {
        val root = repoRoot()
        val jvm = root.listFiles().orEmpty().mapNotNull { File(it, "api/jvm").listFiles()?.toList() }.flatten().filter { it.name.endsWith(".api") }
        val klib = root.listFiles().orEmpty().mapNotNull { File(it, "api").listFiles()?.toList() }.flatten().filter { it.name.endsWith(".klib.api") }
        val builders = jvm.flatMap(::jvmBuilders) + klib.flatMap(::klibBuilders)
        val cacheless = builders.filter { (_, line) -> CACHE_JVM !in line && CACHE_KLIB !in line }
        val optional = builders.filter { (_, line) -> "DefaultConstructorMarker" in line || "\$default" in line || "$CACHE_KLIB?" in line }
        assertAll(
            { assertTrue(jvm.size > 10 && klib.size > 10, "the rig: read ${jvm.size} JVM and ${klib.size} klib dumps") },
            { assertTrue(builders.any { (file, _) -> file.endsWith(".klib.api") }, "the rig: the gate's constructor is found in its klib dump") },
            { assertTrue(builders.any { (file, _) -> file.endsWith("kuilt-identity.api") }, "the rig: and in its JVM dump") },
            { assertEquals(emptyList(), cacheless.map { "${it.first}: ${it.second.trim()}" }, "builds a gate without the host's persona cache") },
            { assertEquals(emptyList(), optional.map { "${it.first}: ${it.second.trim()}" }, "builds a gate with a defaulted or nullable cache") },
        )
    }

    /** The lines of [dump] that build a gate: a constructor of the gate's class, or anything returning one. */
    private fun jvmBuilders(dump: File): List<Pair<String, String>> {
        var inGate = false
        return dump.readLines().mapNotNull { line ->
            if (line.startsWith("public ") && " class " in line) inGate = line.contains(" $GATE_JVM ") || line.endsWith(" $GATE_JVM {")
            val builds = (inGate && " <init> " in line) || line.trimEnd().endsWith(")L$GATE_JVM;")
            if (builds) "${dump.parentFile.parentFile.parentFile.name}/${dump.name}" to line else null
        }
    }

    /** As [jvmBuilders], from a klib dump, where a suspend function keeps its return type. */
    private fun klibBuilders(dump: File): List<Pair<String, String>> = dump.readLines().mapNotNull { line ->
        val declaration = line.substringBefore(" // ")
        val builds = "$GATE_KLIB.<init>|" in line || declaration.trimEnd().endsWith("): $GATE_KLIB")
        if (builds) "${dump.parentFile.parentFile.name}/${dump.name}" to declaration else null
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        error("no settings.gradle.kts above ${System.getProperty("user.dir")}")
    }

    private companion object {
        const val GATE_JVM = "us/tractat/kuilt/identity/DeviceProofGate"
        const val GATE_KLIB = "us.tractat.kuilt.identity/DeviceProofGate"
        const val CACHE_JVM = "Lus/tractat/kuilt/identity/PersonaCache;"
        const val CACHE_KLIB = "us.tractat.kuilt.identity/PersonaCache"
    }
}
