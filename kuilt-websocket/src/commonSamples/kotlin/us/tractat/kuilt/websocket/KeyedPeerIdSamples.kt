package us.tractat.kuilt.websocket

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.fabric.LinkAdmission
import us.tractat.kuilt.identity.DeviceKey

internal suspend fun sampleKeyedPeerId() {
    // A device names each of its tabs under its own key, one label per tab.
    val device = DeviceKey.generate()
    val tab = KeyedPeerId(device.id, "tab-1")
    check(tab.peerId.value == "${device.id.value}/tab-1")

    // The hub reads the key back out of the id the link announced.
    check(KeyedPeerId.parse(tab.peerId) == tab)

    // A keyed hub admits a link only when the key its link proved is the key the id sits under.
    // Pass it as the `admission` of `hubMesh` or `hostedOverlay`.
    val admission = LinkAdmission.keyed()
    val proven = Principal(device.id.value)
    check(admission.admit(proven, tab.peerId))
    check(admission.admit(proven, KeyedPeerId(device.id, "tab-2").peerId)) // a second tab joins too

    val anotherKey = Principal(DeviceKey.generate().id.value)
    check(!admission.admit(anotherKey, tab.peerId)) // another key cannot take this device's id
    check(!admission.admit(null, tab.peerId)) // nor can a link that proved no key
    check(!admission.admit(proven, PeerId("tab-1"))) // and an id under no key is refused
}
