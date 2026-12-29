package us.tractat.spike.nearby

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import us.tractat.kuilt.core.Loom

/** Only the new build is asked to break off. */
@Suppress("UNUSED_PARAMETER")
internal fun watchedLoom(context: Context, scope: CoroutineScope, serviceId: String, asks: (String) -> Unit): Loom = error("not on an old kuilt")
