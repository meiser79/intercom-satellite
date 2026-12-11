package me.meiser79.intercomsatellite

import android.util.Log
import java.util.ArrayDeque
import java.util.Locale

/** Only local technical events. No peer names, addresses, keys, tokens or audio. */
internal class CallDiagnostics {
    private val events = ArrayDeque<String>()
    private var started = System.nanoTime()
    private var version = "dev"

    fun setVersion(version: String) {
        this.version = version
    }

    @Synchronized
    fun clear() {
        events.clear()
        started = System.nanoTime()
    }

    @Synchronized
    fun event(event: String) {
        if (events.size == 60) events.removeFirst()
        val line =
            String.format(Locale.ROOT, "+%.2fs %s", (System.nanoTime() - started) / 1e9, event)
        events.addLast(line)
        // The same technical events in logcat, so a call that ends early can be traced there.
        Log.i("IntercomSatellite", line)
    }

    fun error(stage: String, error: Throwable?) {
        // Exception messages can contain signed URLs. Record types only.
        val types = generateSequence(error) { it.cause }.take(4).joinToString(" / ") {
            it.javaClass.simpleName
        }
        event("$stage: $types")
    }

    @Synchronized
    fun report(): String = "Intercom Satellite $version\n" + events.joinToString("\n")
}
