plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
}

dependencies {
    testImplementation(project(":kuilt-game"))
    testImplementation(project(":kuilt-raft-test"))
    testImplementation(project(":kuilt-raft"))
    testImplementation(project(":kuilt-crdt"))
    testImplementation(project(":kuilt-quilter"))
    testImplementation(project(":kuilt-core"))
    testImplementation(project(":kuilt-session"))
    testImplementation(project(":kuilt-cluster"))
    testImplementation(project(":kuilt-gossip"))
    testImplementation(project(":kuilt-warp"))
    testImplementation(project(":kuilt-warp-ml"))
    testImplementation(project(":kuilt-warp-runtime"))
    testImplementation(project(":kuilt-websocket"))
    testImplementation(project(":kuilt-test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.kotlinx.serialization.cbor)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.ktor.serverTestHost)
    testImplementation(libs.ktor.serverWebsockets)
    testImplementation(libs.ktor.serverNetty)
    testImplementation(libs.ktor.client.websockets)
    testImplementation(libs.ktor.client.okhttp)
    testRuntimeOnly(libs.logback)
}

// ── A released kuilt in a room with this one (#4572) ─────────────────────────
//
// `src/roomPeer` is a small program that hosts or joins a room and does what its stdin says. It is compiled
// once for each kuilt it runs, and each time against that kuilt alone: a configuration that names only released
// coordinates resolves them from Maven Central, and Gradle puts no project in their place. Each child says which
// jar it runs, and the tests check it. Building kuilt as an included build of another project does swap them, and
// that check is what fails there.
//
// `src/roomPeerCurrent` and `src/roomPeerBelowFloor` hold what the two versions spell differently.

/** Protocol 17, from before the floor: every newer build refuses it by name. The floor release gets a source set beside it. */
val kuiltBelowFloor = "0.7.9"

val roomPeer = "src/roomPeer"
val roomPeerCurrent: SourceSet = sourceSets.create("roomPeerCurrent")
val roomPeerBelowFloor: SourceSet = sourceSets.create("roomPeerBelowFloor")
listOf(roomPeerCurrent, roomPeerBelowFloor).forEach { peer ->
    kotlin.sourceSets.named(peer.name) { kotlin.srcDir("$roomPeer/kotlin") }
    peer.resources.srcDir("$roomPeer/resources")
    // To compile only: at run time each kuilt brings the coroutines it was released with.
    dependencies.add(peer.compileOnlyConfigurationName, libs.kotlinx.coroutines.core)
    dependencies.add(peer.runtimeOnlyConfigurationName, libs.logback)
}

dependencies {
    listOf("kuilt-session", "kuilt-stream").forEach { module ->
        add(roomPeerCurrent.implementationConfigurationName, project(":$module"))
        add(roomPeerBelowFloor.implementationConfigurationName, "us.tractat.kuilt:$module:$kuiltBelowFloor")
    }
}

/** The classpath of each room peer, for the tests that start one. */
abstract class RoomPeerClasspaths : CommandLineArgumentProvider {
    @get:Classpath
    abstract val current: ConfigurableFileCollection

    @get:Classpath
    abstract val belowFloor: ConfigurableFileCollection

    override fun asArguments(): Iterable<String> = listOf(
        "-Droom.peer.current=${current.asPath}",
        "-Droom.peer.belowFloor=${belowFloor.asPath}",
    )
}

tasks.test {
    jvmArgumentProviders += objects.newInstance<RoomPeerClasspaths>().apply {
        current.from(roomPeerCurrent.runtimeClasspath)
        belowFloor.from(roomPeerBelowFloor.runtimeClasspath)
    }
    useJUnitPlatform()
    systemProperty("warp.fl.ws", (project.findProperty("warp.fl.ws") ?: "false").toString())
}
