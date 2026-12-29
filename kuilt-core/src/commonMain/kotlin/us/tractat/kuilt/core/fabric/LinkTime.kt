package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.CoreInternalApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

/**
 * What the links of a mesh read the time from, for a test of another kuilt module that runs on virtual time. Add it to the context that
 * the mesh's factory takes as its `dispatcher`.
 *
 * Without it they read the machine's clock, which hardly moves in such a test. As long as frames keep coming, no link is then ever seen to stall.
 */
@CoreInternalApi
public class LinkTime(internal val source: TimeSource) : AbstractCoroutineContextElement(LinkTime) {
    public companion object Key : CoroutineContext.Key<LinkTime>
}
