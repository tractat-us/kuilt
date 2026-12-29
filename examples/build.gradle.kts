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
// once for each kuilt in `roomPeerBuilds`, and each time against that kuilt alone: a configuration that names only
// published coordinates resolves them from a repository, and Gradle puts no project in their place. Each child says
// which jar it runs, and the tests check it. Building kuilt as an included build of another project does swap them,
// and that check is what fails there.
//
// `src/roomPeer<spelling>` holds what that kuilt spells in its own way: its `MeshOf.kt`. `src/roomPeerSharing` is for
// the kuilts that share a room, its data and a log.

/** A kuilt to run room peers on: a [release], or this checkout with none. */
class RoomPeerBuild(val name: String, val release: String?, val sharesARoom: Boolean, val spelling: String = name)

/** The older kuilt that shares a room, its data and a log with this checkout, if there is one yet: see `gradle.properties`. */
val oldKuilt: String? = providers.gradleProperty("oldKuilt").orNull?.ifBlank { null }

/**
 * The tests run every build in this list. One that [shares a room][RoomPeerBuild.sharesARoom] hosts this checkout and
 * is its guest. The others are from before the floor, and are refused by name. Nothing in the tests names a build.
 */
val roomPeerBuilds = listOfNotNull(
    RoomPeerBuild("Current", release = null, sharesARoom = true),
    // Once `MeshOf.kt` of this checkout no longer compiles on it, it gets one of its own, in `src/roomPeerOld`.
    oldKuilt?.let { RoomPeerBuild("Old", release = it, sharesARoom = true, spelling = "Current") },
    // Protocol 17.
    RoomPeerBuild("BelowFloor", release = "0.7.9", sharesARoom = false),
)

/** Tells the tests of one room peer build: its release, whether it shares a room, and its classpath. */
abstract class RoomPeerClasspath : CommandLineArgumentProvider {
    @get:Input
    abstract val name: Property<String>

    @get:Input
    abstract val about: Property<String>

    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    override fun asArguments(): Iterable<String> = listOf("-Droom.peer.${name.get()}=${about.get()}|${classpath.asPath}")
}

roomPeerBuilds.forEach { build ->
    val peer: SourceSet = sourceSets.create("roomPeer${build.name}")
    kotlin.sourceSets.named(peer.name) {
        kotlin.srcDirs("src/roomPeer/kotlin", "src/roomPeer${build.spelling}/kotlin")
        if (build.sharesARoom) kotlin.srcDir("src/roomPeerSharing/kotlin")
    }
    peer.resources.srcDir("src/roomPeer/resources")
    dependencies {
        // To compile only: at run time each kuilt brings the coroutines it was released with.
        add(peer.compileOnlyConfigurationName, libs.kotlinx.coroutines.core)
        add(peer.compileOnlyConfigurationName, libs.kotlinx.serialization.cbor)
        add(peer.runtimeOnlyConfigurationName, libs.logback)
        val modules = listOf("kuilt-session", "kuilt-stream") + listOfNotNull("kuilt-raft".takeIf { build.sharesARoom })
        modules.forEach { module ->
            add(peer.implementationConfigurationName, build.release?.let { "us.tractat.kuilt:$module:$it" } ?: project(":$module"))
        }
    }
    tasks.test {
        jvmArgumentProviders += objects.newInstance<RoomPeerClasspath>().apply {
            name = build.name
            about = "${build.release.orEmpty()}|${build.sharesARoom}"
            classpath.from(peer.runtimeClasspath)
        }
    }
}

tasks.test {
    useJUnitPlatform()
    systemProperty("warp.fl.ws", (project.findProperty("warp.fl.ws") ?: "false").toString())
}
