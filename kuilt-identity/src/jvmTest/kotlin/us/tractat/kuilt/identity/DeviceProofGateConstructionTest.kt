package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The **absent** column of `DeviceProofGateCacheMatrixTest`: no public path builds a
 * [DeviceProofGate] without a [PersonaCache] (#4070). A gate that gave itself an empty cache proved a
 * revoked device withholding its revocation as its persona, whatever the host had heard, so the
 * cache is required rather than defaulted.
 *
 * Read off the JVM class, because common code cannot list constructors. It sees every public
 * constructor of the gate and every public method of its companion that returns one. It does not see
 * a top-level factory elsewhere in the module or in another module; the gate's ABI dumps list every
 * such declaration, and today there is none.
 */
class DeviceProofGateConstructionTest {
    @Test
    fun everyPublicWayToBuildAGateTakesTheHostsPersonaCache() {
        val constructors = DeviceProofGate::class.java.constructors.filter { Modifier.isPublic(it.modifiers) }
        // The companion by name, so this reads the same with or without one.
        val companions = DeviceProofGate::class.java.declaredClasses.filter { it.simpleName == "Companion" }
        val factories = companions.flatMap { it.methods.toList() }.filter { it.returnType == DeviceProofGate::class.java }
        val cacheless = constructors.filter { PersonaCache::class.java !in it.parameterTypes }.map { it.toGenericString() } +
            factories.filter { PersonaCache::class.java !in it.parameterTypes }.map { it.toGenericString() }
        assertAll(
            { assertTrue(constructors.isNotEmpty(), "the rig: the gate has a public constructor to read") },
            { assertEquals(emptyList(), cacheless, "builds a gate without the host's persona cache") },
        )
    }
}
