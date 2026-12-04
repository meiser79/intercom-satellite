package me.meiser79.intercomsatellite;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.*;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.PowerManager;
import android.os.SystemClock;

/**
 * Keeps the relay alive while the phone sleeps (docs/Relay.md in the gateway's repository,
 * "Reachability and battery"). An alarm that may come in Doze wakes the phone every few
 * minutes for {@link RelayClient#keepalive()}, after the kiosks from the relay are asked
 * directly ({@link Engine#checkRelayedDirect()}): often enough for mobile carriers' NATs and a
 * proxy in front of Home Assistant set to 10 minutes, rarely enough for the battery. A change of
 * the default network, e.g. leaving the Wi-Fi, brings the relay back on the new one at once.
 */
final class RelayWatch {
    /**
     * Inexact, so Android may bring it up to three quarters of that later, 7 minutes at most;
     * exact alarms would need another permission.
     */
    static final long EVERY = 4 * 60_000;

    private static final String ACTION = "me.meiser79.intercomsatellite.RELAY_KEEPALIVE";
    private final Context context;
    private final AlarmManager alarms;
    private final PendingIntent tick;
    private final ConnectivityManager connectivity;
    private volatile Engine engine;
    private boolean armed;
    private Network network;

    private final BroadcastReceiver fired =
            new BroadcastReceiver() {
                public void onReceive(Context c, Intent i) {
                    synchronized (RelayWatch.this) {
                        armed = false;
                    }
                    Engine e = engine;
                    RelayClient r = e == null ? null : e.relay;
                    if (r == null) return;
                    // The alarm holds the CPU only during onReceive; the keepalive waits for the
                    // network, so it gets its own wake lock.
                    PowerManager.WakeLock awake = awake();
                    new Thread(
                                    () -> {
                                        try {
                                            // Home while asleep: a kiosk that answers directly
                                            // pauses the relay, and no keepalive is needed.
                                            e.checkRelayedDirect();
                                            r.keepalive();
                                        } catch (InterruptedException ignored) {
                                        } finally {
                                            sync(e);
                                            // A tunnel that was found gone is opened anew on
                                            // the relay's thread; the lock then runs out alone.
                                            RelayClient.State s = r.state();
                                            if ((s == RelayClient.State.CONNECTED
                                                            || s == RelayClient.State.PAUSED)
                                                    && awake.isHeld()) awake.release();
                                        }
                                    },
                                    "relay-keepalive")
                            .start();
                }
            };

    private final ConnectivityManager.NetworkCallback networks =
            new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network n) {
                    Network before;
                    synchronized (RelayWatch.this) {
                        before = network;
                        network = n;
                    }
                    // The first call only tells the network there is at the start.
                    Engine e = engine;
                    if (before != null && !before.equals(n) && e != null) {
                        awake();
                        e.networkChanged();
                    }
                }
            };

    /** Holds the CPU awake long enough to reach Home Assistant and the gateway. */
    private PowerManager.WakeLock awake() {
        PowerManager.WakeLock w =
                context.getSystemService(PowerManager.class)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IntercomSatellite:relay");
        w.acquire(40_000);
        return w;
    }

    RelayWatch(Context c) {
        context = c;
        alarms = c.getSystemService(AlarmManager.class);
        connectivity = c.getSystemService(ConnectivityManager.class);
        tick =
                PendingIntent.getBroadcast(
                        c,
                        0,
                        new Intent(ACTION).setPackage(c.getPackageName()),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        c.registerReceiver(fired, new IntentFilter(ACTION), Context.RECEIVER_NOT_EXPORTED);
        connectivity.registerDefaultNetworkCallback(networks);
    }

    /**
     * Sets the alarm while the relay is wanted, i.e. on and not paused at home, and takes it away
     * otherwise; called on each change of the intercom.
     */
    synchronized void sync(Engine e) {
        engine = e;
        RelayClient r = e == null ? null : e.relay;
        RelayClient.State s = r == null ? RelayClient.State.OFF : r.state();
        boolean want = s != RelayClient.State.OFF && s != RelayClient.State.PAUSED;
        if (want && !armed) {
            alarms.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + EVERY,
                    tick);
            armed = true;
        } else if (!want && armed) {
            alarms.cancel(tick);
            armed = false;
        }
    }

    void close() {
        synchronized (this) {
            alarms.cancel(tick);
            armed = false;
            engine = null;
        }
        context.unregisterReceiver(fired);
        connectivity.unregisterNetworkCallback(networks);
    }
}
