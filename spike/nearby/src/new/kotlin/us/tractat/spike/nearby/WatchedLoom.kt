package us.tractat.spike.nearby

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.nearby.GmsNearbyApi
import us.tractat.kuilt.nearby.NearbyApi
import us.tractat.kuilt.nearby.NearbyLoom

/** A loom that says `request` or `accept` just before it asks Google's library for that. */
internal fun watchedLoom(context: Context, scope: CoroutineScope, serviceId: String, asks: (String) -> Unit): Loom {
    val radio = GmsNearbyApi(context, scope)
    val watched = object : NearbyApi by radio {
        override suspend fun requestConnection(displayName: String, endpointId: String) {
            asks("request")
            radio.requestConnection(displayName, endpointId)
        }

        override suspend fun acceptConnection(endpointId: String) {
            asks("accept")
            radio.acceptConnection(endpointId)
        }
    }
    return NearbyLoom(watched, serviceId)
}
