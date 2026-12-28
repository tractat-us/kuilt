package us.tractat.kuilt.session.admit

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [AdmitMessage.Hello]'s wire-form constructor still carries [HelloWireForm] (#2117). Dropping the
 * marker compiles, changes no API dump and fails no other test, yet lets a sender leave the version out again.
 *
 * The marker is not kept for runtime reflection, so this reads its name out of the class file, which
 * names it only where it is applied. It cannot see which constructor that is.
 */
class HelloWireFormMarkerTest {
    @Test
    fun `the wire form constructor needs an opt-in`() {
        val classFile = assertNotNull(AdmitMessage.Hello::class.java.getResourceAsStream("AdmitMessage\$Hello.class"))
            .use { it.readBytes().toString(Charsets.ISO_8859_1) }
        assertTrue("Lus/tractat/kuilt/session/admit/HelloWireForm;" in classFile, "Hello's class file names no opt-in marker")
    }
}
