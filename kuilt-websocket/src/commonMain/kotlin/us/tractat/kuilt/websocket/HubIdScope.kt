package us.tractat.kuilt.websocket

import us.tractat.kuilt.core.DerivedIdScope

/**
 * The scope a hub link loom reports for [declared]: [DerivedIdScope.PerRoom] as it is, and a
 * [DerivedIdScope.PerHub] renamed to its hub URL's origin and path, the form a device proof names
 * ([DialTarget]), so two spellings of one hub derive one id.
 *
 * @throws IllegalArgumentException when a per-hub scope names no URL a proof could be made out to.
 */
internal fun hubIdScope(declared: DerivedIdScope): DerivedIdScope = when (declared) {
    DerivedIdScope.PerRoom -> declared
    is DerivedIdScope.PerHub -> DerivedIdScope.PerHub(DialTarget.of(declared.hub).named())
}

/**
 * Refuses a dial to [url] when [scope] is per hub and [url] is another hub: an id derived for one
 * hub goes to no other, so one persona on two hubs presents two ids.
 */
internal fun requireScopedHub(scope: DerivedIdScope, url: String) {
    if (scope !is DerivedIdScope.PerHub) return
    val dialled = DialTarget.of(url).named()
    require(dialled == scope.hub) {
        "a hub link declared per hub for ${scope.hub} dials only that hub, got $dialled"
    }
}

private fun DialTarget.named(): String = audience + resource
