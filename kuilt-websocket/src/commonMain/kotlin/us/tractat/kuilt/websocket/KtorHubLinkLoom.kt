package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineDispatcher
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.Weft
import kotlin.random.Random

/**
 * A hub-spoke mesh client whose every dial says who it is.
 *
 * [KtorMeshClientLoom] fixes its peer id when it is built; this loom takes it from [weft], fresh on
 * every [weave]. So one loom dials a hub as several of the device's personas, one link per persona,
 * each under its own key's [KeyedPeerId], and switching persona builds no new loom. That is the shape
 * a [DeviceProofDialer] needs: `weft = { dialer.hubDialContext(url, actAs(), label) }`.
 */
public class KtorHubLinkLoom(
    private val httpClient: HttpClient,
    private val dispatcher: CoroutineDispatcher,
    private val weft: Weft<HubDialContext>,
    private val random: Random = Random.Default,
    private val policy: DeliveryPolicy = DeliveryPolicy.Reliable,
) : Loom {
    override fun capability(): TransportCapability =
        TransportCapability(
            roles = setOf(TransportRole.ServerRelay, TransportRole.Data),
            availability = FabricAvailability.Available,
        )

    override suspend fun weave(rendezvous: Rendezvous): Seam = TODO("#3953 part two")
}

/**
 * The refusal a link's close code [code] names, or `null` when it names none: one of the hub's own
 * [HubCloseCode]s, or 1009 on a dial that sent a graph frame, which only the graph frame comes near.
 */
internal fun hubRefusalOf(code: Short?, sentGraph: Boolean): HubCloseCode? = TODO("#3953 part two")
