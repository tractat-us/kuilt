import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import javax.inject.Inject

/** Runs `:kuilt-wire-dump` over one module's JVM classes (#4572). */
@DisableCachingByDefault(because = "each kind of run says for itself")
abstract class WireFormats : DefaultTask() {

    @get:Inject
    abstract val exec: ExecOperations

    @get:Input
    abstract val module: Property<String>

    /** The module's own classes, where the serializers are looked for. */
    @get:Classpath
    abstract val classes: ConfigurableFileCollection

    /** What they need to load, and the program. */
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    /** The committed file. It may be missing: a module without serializers has none. */
    @get:Internal
    abstract val dump: RegularFileProperty

    protected fun run(command: String) {
        exec.javaexec {
            mainClass.set("us.tractat.kuilt.wiredump.WireFormatsKt")
            classpath(classes, this@WireFormats.classpath)
            args(command, module.get(), dump.get().asFile.path, classes.asPath)
        }
    }
}

@CacheableTask
abstract class CheckWireFormats : WireFormats() {

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    val committed get() = dump

    @get:OutputFile
    abstract val marker: RegularFileProperty

    @TaskAction
    fun check() {
        run("check")
        marker.get().asFile.apply { parentFile.mkdirs() }.writeText("ok\n")
    }
}

@DisableCachingByDefault(because = "it writes into the source tree")
abstract class UpdateWireFormats : WireFormats() {

    @TaskAction
    fun update() = run("update")
}
