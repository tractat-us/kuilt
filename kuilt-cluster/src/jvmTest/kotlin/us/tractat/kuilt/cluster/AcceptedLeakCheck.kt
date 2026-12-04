package us.tractat.kuilt.cluster

/**
 * The leak check a real-socket teardown runs after `server.stop()` and its own `cancelChildren()`
 * (#4095): `null` when every connection [accepted] recorded is closed, otherwise the failure to
 * report. It returns the failure rather than throwing it, so a teardown in a `finally` can attach it
 * to the test body's own failure instead of replacing it.
 *
 * [recorded] is how many times the server's `channelPipelineConfig` fired. It is the witness that the
 * check saw anything at all: with the recording hook unwired, [AcceptedChannels.requireAllClosed]
 * reads an empty list and passes, which is green by absence. Every test that calls this dials the
 * server at least once before it can pass, so a recorded count of zero is a broken rig, not a quiet
 * run.
 */
internal fun acceptedLeak(
    accepted: AcceptedChannels,
    recorded: Int,
    seams: () -> String,
): Throwable? {
    if (recorded == 0) {
        return IllegalStateException(
            "sever-before-stop rig: the server recorded no accepted connection, so the leak check had " +
                "nothing to check; is channelPipelineConfig still wired to AcceptedChannels.record? (#4095)",
        )
    }
    return try {
        accepted.requireAllClosed(seams)
        null
    } catch (leak: IllegalStateException) { // ALLOW-ise: requireAllClosed is not suspend, so no cancellation can reach this arm
        leak
    }
}
