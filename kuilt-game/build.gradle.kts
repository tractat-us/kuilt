plugins {
    id("kuilt.kmp-library")
    alias(libs.plugins.kotlinSerialization)
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":kuilt-core"))
            api(project(":kuilt-raft"))
            // Promoted from the transitive `implementation(:kuilt-cluster) → api(:kuilt-session)`
            // edge to a direct `api` because the room-backed bootstrap (`gameOverRoom`) returns a
            // `RoomGameSession` whose public surface exposes session types (`Room`,
            // `MembershipEvent`, `Member`). Acyclic: `kuilt-session` does not depend on `kuilt-game`.
            api(project(":kuilt-session"))
            // `api` because `GamePresence` and the bootstraps that build it take the presence
            // replicator's `MonotonicMillis` clock (#3623): a consumer passing one must name the type.
            api(project(":kuilt-quilter"))
            // The approved :kuilt-game → :kuilt-cluster direction (#1349): game grows a federated
            // bootstrap (gameNodeRoomFederated) that documents/consumes cluster's game-agnostic
            // two-tier substrate (AttachmentDirectory / OverlayServer). Cluster never depends on
            // game, so no cycle. PR 2 moves launchCoreLearnerAdmission down into cluster over this
            // edge.
            implementation(project(":kuilt-cluster"))
            implementation(project(":kuilt-gossip"))
            // `api`: `gameHost`, `gameHosted` and `gameHostedRoom` take a `HeartbeatConfig`.
            api(project(":kuilt-liveness"))
            // `api`: `GamePresence` names its peers by `ReplicaId`.
            api(project(":kuilt-crdt"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.atomicfu)
            implementation(libs.kotlin.logging)
            implementation(libs.kotlinx.serialization.core)
            implementation(libs.kotlinx.serialization.cbor)
        }
        commonTest.dependencies {
            implementation(project(":kuilt-raft-test"))
            implementation(project(":kuilt-test"))
            implementation(project(":kuilt-gossip-test"))
            // Fake device keys for the rooms these tests build: no WebCrypto wait on wasmJs.
            implementation(project(":kuilt-identity-test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            // Compile scope: PresenceWallClockWarningTest reads what is logged through a Logback ListAppender.
            implementation(libs.logback)
        }
        androidUnitTest.dependencies {
            runtimeOnly(libs.logback)
        }
    }
}
