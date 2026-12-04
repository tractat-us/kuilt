package us.tractat.kuilt.identity

/**
 * One way to break [PersonaRules], for the model checker's controls: each names the rule it weakens.
 * With none, the engine is the six rules #3971 adopted. The engine's one test hook: shipped code
 * never passes one ([PersonaGraph] builds every engine with `null`), and the mutants are exercised
 * only by the checker in this module's tests.
 */
internal enum class SixMutant {
    /** Rule 3: a revocation's authority over an endorsement is judged in the revocation's own context only. */
    NoJoinedContext,

    /** Rule 3: a revocation kills only while its signer is not itself revoked anywhere in the set (S1's fallback, judged in the full graph). */
    KillJudgedInFullGraph,

    /** Rule 3: a recovery method's revocation kills nothing. */
    RecoveryRevocationKillsNothing,

    /** Rule 2: an ordinary key signs as a trusted one does. */
    OrdinarySigns,

    /** Rule 2: a device may retire a persona whose inception commits a recovery method. */
    DeviceRetiresWithRecovery,

    /** Rule 1: a statement by K stops standing once a revocation of K that had not seen it stands. */
    LaterRevocationVoids,

    /** Rule 4: a killed key's own endorsements still carry the chain. */
    KilledKeysCarry,

    /** Rule 4: a key's rank is the first edge's in arrival order, not the best. */
    FirstEdgeRank,

    /** Rule 5: `keep` is ignored, so a revoked first key's endorsements all fall. */
    NoFirstKeyKeep,

    /**
     * Rule 5 read as #3971 Q5's Reading 1: `keep` has force on any revoked key, which still carries
     * the keys every revocation of it keeps. The likeliest misreading a reference could share with
     * the engine, so it is P11's independence control.
     */
    KeepOnAnyKey,

    /** Beside the rules: a fork is never reported. */
    ForksUnreported,

    /** The honest write: sign from everything held, leaving nothing out. */
    HonestWriteFromEverything,

    /** The honest write's own path takes every endorsement of the writer's key, a thief's included. */
    OwnPathFromEveryEndorsement,

    /** The honest write: each held statement checked alone beside the writer's own path, not on the union (#4006's honest write). */
    HonestWritePerStatement,

    /**
     * #4066 dropped, the engine before it: a key may reveal as a recovery method and stay a device,
     * and a passkey's honest write keeps all it saw. The first key's reveal is still refused (#4025).
     * The Alloy model's `RevealUnchecked`.
     */
    RevealUnchecked,

    /**
     * #4066's option A: the reveal rules hold, but a passkey's honest write keeps the endorsements of
     * its own key, so a thief's endorsement of that key refuses every later reveal. The Alloy
     * model's `RecoveryWritesAll`.
     */
    RecoveryWritesAll,
}
