package me.meiser79.intercomsatellite

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * Keeps the relay alive while the phone sleeps (docs/Relay.md in the gateway's repository,
 * "Reachability and battery"). An alarm that may come in Doze wakes the phone every few minutes
 * for [RelayClient.keepalive], after the kiosks from the relay are asked directly
 * ([Engine.checkRelayedDirect]): often enough for mobile carriers' NATs and a proxy in front of
 * Home Assistant set to 10 minutes, rarely enough for the battery. A change of the default
 * network, e.g. leaving the Wi-Fi, brings the relay back on the new one at once.
 */
internal class RelayWatch(private val context: Context) {
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val tick =
        PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION).setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    @Volatile private var engine: Engine? = null
    private var armed = false
    private var network: Network? = null

    private val fired =
        object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                synchronized(this@RelayWatch) { armed = false }
                val e = engine ?: return
                val r = e.relay ?: return
                // The alarm holds the CPU only during onReceive; the keepalive waits for the
                // network, so it gets its own wake lock.
                val awake = awake()
                Thread(
                        {
                            try {
                                // Home while asleep: a kiosk that answers directly pauses the
                                // relay, and no keepalive is needed.
                                e.checkRelayedDirect()
                                r.keepalive()
                            } catch (ignored: InterruptedException) {
                            } finally {
                                sync(e)
                                // A tunnel that was found gone is opened anew on the relay's
                                // thread; the lock then runs out alone.
                                val s = r.state()
                                if ((s == RelayClient.State.CONNECTED ||
                                        s == RelayClient.State.PAUSED) && awake.isHeld
                                ) awake.release()
                            }
                        },
                        "relay-keepalive",
                    )
                    .start()
            }
        }

    private val networks =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                val before = synchronized(this@RelayWatch) { network.also { network = n } }
                // The first call only tells the network there is at the start.
                val e = engine
                if (before != null && before != n && e != null) {
                    awake()
                    e.networkChanged()
                }
            }
        }

    init {
        ContextCompat.registerReceiver(context, fired, IntentFilter(ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
        connectivity.registerDefaultNetworkCallback(networks)
    }

    /** Holds the CPU awake long enough to reach Home Assistant and the gateway. */
    private fun awake(): PowerManager.WakeLock =
        context
            .getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IntercomSatellite:relay")
            .apply { acquire(40_000) }

    /**
     * Sets the alarm while the relay is wanted, i.e. on and not paused at home, and takes it away
     * otherwise; called on each change of the intercom.
     */
    @Synchronized
    fun sync(e: Engine?) {
        engine = e
        val s = e?.relay?.state() ?: RelayClient.State.OFF
        val want = s != RelayClient.State.OFF && s != RelayClient.State.PAUSED
        if (want && !armed) {
            alarms.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + EVERY,
                tick,
            )
            armed = true
        } else if (!want && armed) {
            alarms.cancel(tick)
            armed = false
        }
    }

    fun close() {
        synchronized(this) {
            alarms.cancel(tick)
            armed = false
            engine = null
        }
        context.unregisterReceiver(fired)
        connectivity.unregisterNetworkCallback(networks)
    }

    companion object {
        /**
         * Inexact, so Android may bring it up to three quarters of that later, 7 minutes at most;
         * exact alarms would need another permission.
         */
        const val EVERY = 4 * 60_000L

        private const val ACTION = "me.meiser79.intercomsatellite.RELAY_KEEPALIVE"
    }
}
