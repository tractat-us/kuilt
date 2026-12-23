package us.tractat.kuilt.nw

/**
 * When an [NwLoom]'s [weave][NwLoom.weave] returns: once the seam has its first peer, or at once.
 *
 * It is the loom's choice rather than the rendezvous's, so every weave on one loom behaves alike, a repeat of the
 * same rendezvous included, and so do the looms built for other platforms over the same [NwLoom]: `appleNwLoom`,
 * `desktopNwLoom` and `androidNwLoom` all take it.
 */
public enum class NwWeaveReturn {
    /**
     * Once the seam has reached its first peer. A weave that reaches nobody within the loom's weave timeout closes
     * its seam and throws [NwUnreachableException], so the device stops advertising. The default.
     */
    OnFirstPeer,

    /**
     * At once, with a seam that may have no peer yet: its [peers][us.tractat.kuilt.core.Seam.peers] are this
     * device alone and its state is `Weaving`. It goes on advertising, browsing and accepting until it is closed,
     * and turns `Woven` when the first peer arrives. Nothing times out, so the seam is the caller's to close.
     *
     * For a lobby that devices join and leave: the device that opens it first is alone, and has to stay listed
     * until somebody comes (#4384). A weave on a closed loom still throws, and so does one whose seam tears while
     * it is being set up.
     *
     * @sample us.tractat.kuilt.nw.samples.openALobbyAlone
     */
    AtOnce,
}
