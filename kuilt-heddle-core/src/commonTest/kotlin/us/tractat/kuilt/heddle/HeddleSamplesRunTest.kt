package us.tractat.kuilt.heddle

import kotlin.test.Test

/**
 * Runs every zero-argument `@sample` in `:kuilt-heddle-core`.
 *
 * A sample is *compiled* as part of `commonTest`, so a stale API breaks the build — but its
 * `check(…)` calls execute only if something calls the function. See `CrdtSamplesRunTest` for the
 * incident that motivated this: a sample that asserted something false compiled, was quoted
 * verbatim into the cookbook, and `verifyDocCitations` faithfully proved the quote matched. The
 * citation gate answers "does the quote match the source?"; running the sample is the only thing
 * that answers "is the source true?" (#2116).
 *
 * `:kuilt-heddle`'s own samples (`sampleHeddleNode`, `sampleHeddleGoverned`) are not here: they
 * take a `Seam` and a `CoroutineScope` receiver, so they cannot be called without a fixture, and
 * `verifySamplesAreRun` exempts every parameterised sample for that reason.
 * `HeddleNodeSamplesRunTest` in `:kuilt-heddle` runs those two over a fixture.
 */
class HeddleSamplesRunTest {

    @Test
    fun entitlementLedgerMergeHolds() = sampleEntitlementLedgerMerge()

    @Test
    fun entitlementLedgerLifecycleHolds() = sampleEntitlementLedgerLifecycle()

    @Test
    fun weightOrderingHolds() = sampleWeightOrdering()

    @Test
    fun policyPickHolds() = samplePolicyPick()

    @Test
    fun fairShareAllocatorHolds() = sampleFairShareAllocator()

    @Test
    fun topologyFromDocumentHolds() = sampleTopologyFromDocument()

    @Test
    fun topologyDraftHolds() = sampleTopologyDraft()

    @Test
    fun topologyToDocumentHolds() = sampleTopologyToDocument()

    @Test
    fun topologyChangesHold() = sampleTopologyChanges()

    @Test
    fun topologyChangeHistoryHolds() = sampleTopologyChangeHistory()

    @Test
    fun topologyDocumentEditsHold() = sampleTopologyDocumentEdits()

    @Test
    fun appSettingsHold() = sampleAppSettings()

    @Test
    fun topologyKindEditsHold() = sampleTopologyKindEdits()

    @Test
    fun topologyDocumentJsonSchemaHolds() = sampleTopologyDocumentJsonSchema()

    @Test
    fun topologyDiffHolds() = sampleTopologyDiff()

    @Test
    fun attachedChildrenHold() = sampleAttachedChildren()

    @Test
    fun childTemplateDocumentHolds() = sampleChildTemplateDocument()

    @Test
    fun groupPathRoundTripHolds() = sampleGroupPathRoundTrip()

    @Test
    fun consumerProblemsHold() = sampleConsumerProblems()

    @Test
    fun localLeaseHolds() = sampleLocalLease()

    @Test
    fun explainWaitHolds() = sampleExplainWait()

    @Test
    fun concurrencyCeilingHolds() = sampleConcurrencyCeiling()

    @Test
    fun reconcileLeasesHolds() = sampleReconcileLeases()

    @Test
    fun localReloadHolds() = sampleLocalReload()

    @Test
    fun localPersistenceHolds() = sampleLocalPersistence()

    @Test
    fun localDeltasHold() = sampleLocalDeltas()

    @Test
    fun buildFarmHolds() = sampleBuildFarm()

    @Test
    fun nestedAttachHolds() = sampleNestedAttach()

    @Test
    fun previewQueuesHolds() = samplePreviewQueues()

    @Test
    fun snapshotViewHolds() = sampleSnapshotView()

    @Test
    fun shareLineHolds() = sampleShareLine()

    @Test
    fun waitLineHolds() = sampleWaitLine()

    @Test
    fun shareLineLagHolds() = sampleShareLineLag()

    @Test
    fun shareLineHadHolds() = sampleShareLineHad()

    @Test
    fun shareLineBasesHolds() = sampleShareLineBases()

    @Test
    fun weightBudgetHolds() = sampleWeightBudget()

    @Test
    fun fairShareQueueHolds() = sampleFairShareQueue()

    @Test
    fun admitExternalHolds() = sampleAdmitExternal()

    @Test
    fun shrinkAfterPickHolds() = sampleShrinkAfterPick()

    @Test
    fun refusalsHold() = sampleRefusals()

    @Test
    fun localBootRefusalHolds() = sampleLocalBootRefusal()

    @Test
    fun snapshotPreviewQueuesHolds() = sampleSnapshotPreviewQueues()

    @Test
    fun templateCeilingHolds() = sampleTemplateCeiling()

    @Test
    fun queueStatusHolds() = sampleQueueStatus()

    @Test
    fun waitReasonHolds() = sampleWaitReason()

    @Test
    fun runnerPoolHolds() = sampleRunnerPool()

    @Test
    fun revisionHolds() = sampleRevision()

    @Test
    fun runningTopologyHolds() = sampleRunningTopology()

    @Test
    fun checkedApplyHolds() = sampleCheckedApply()

    @Test
    fun previewApplyHolds() = samplePreviewApply()

    @Test
    fun previewApplyFromSnapshotHolds() = samplePreviewApplyFromSnapshot()

    @Test
    fun sharesOverACandidateHold() = sampleSharesOverACandidate()

    @Test
    fun minimalEditorHolds() = sampleMinimalEditor()
}
