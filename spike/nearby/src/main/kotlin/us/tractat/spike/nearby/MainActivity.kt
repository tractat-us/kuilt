package us.tractat.spike.nearby

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * One phone of a run in `spike/PHONE-CHECKS.md`. `spike/phone_checks.py` starts it with `am start --es run "<role> [name=value]…"`, and reads
 * what it says from logcat, under the tag [TAG]. The screen is green while the other phone is there, and red once it has gone.
 */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var screen: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before kuilt's first logger. Without it, and with no SLF4J backend here, its lines would go nowhere.
        System.setProperty("kotlin-logging-to-android-native", "true")
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        screen = TextView(this).apply { textSize = 14f; setPadding(48, 160, 48, 48) }
        setContentView(screen)

        val arguments = intent.getStringExtra("run")
        if (arguments == null) {
            screen.text = "A Mac starts the checks: see spike/PHONE-CHECKS.md."
            return
        }
        scope.launch {
            val probe = NearbyProbe(applicationContext, scope, arguments.split(' ').filter { it.isNotBlank() }, ::say, ::show)
            try {
                probe.run()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                say("${System.currentTimeMillis()} [probe] FAILED $failure")
            }
            say("===PROBE-END===")
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun say(line: String) {
        Log.i(TAG, line)
        runOnUiThread { screen.text = "$line\n${screen.text.take(3_000)}" }
    }

    private fun show(peers: Int) = runOnUiThread { screen.setBackgroundColor(if (peers > 1) GREEN else RED) }

    private companion object {
        const val TAG = "kuilt-check"
        val GREEN = Color.rgb(0, 90, 0)
        val RED = Color.rgb(140, 0, 0)
    }
}
