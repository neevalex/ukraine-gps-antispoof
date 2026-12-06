package dev.local.gpsguard;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Watches GPS fixes that other apps already request (passive provider, no extra battery),
 * compares them with the Wi-Fi/cell "network" position, and when GPS is clearly lying
 * (spoofed) tells the GNSS chip to drop its aiding data so it re-acquires from scratch.
 *
 * Runs as a foreground service with a permanent status notification so the OS keeps it alive.
 * On Android 14+ users can swipe the notification away; it is re-posted immediately
 * (the service itself keeps running either way).
 */
public class GuardService extends Service implements LocationListener {

    static final String TAG = "GpsGuard";
    /** Test hook (adb only): feed a fake spoofed fix through the detector. */
    static final String ACTION_SIMULATE = "dev.local.gpsguard.SIMULATE";
    static final String ACTION_RESET_NOW = "dev.local.gpsguard.RESET_NOW";
    /** Sent by MainActivity when the periodic-reset setting changes. */
    static final String ACTION_SETTINGS = "dev.local.gpsguard.SETTINGS";
    /** Fired when the user swipes the notification away: put it back. */
    static final String ACTION_REPOST = "dev.local.gpsguard.REPOST";

    // --- Tuning ---
    /** GPS and network positions may disagree by at least this much before we call it spoofing. */
    static final float MISMATCH_MIN_M = 5000f;
    /** Network fixes older than this are not used for comparison. */
    static final long NET_MAX_AGE_MS = 120_000;
    /** Extra slack per second of network-fix age (covers driving/trains between fixes). */
    static final float NET_AGE_SLACK_M_PER_S = 50f;
    /** Network fixes less accurate than this are ignored. */
    static final float NET_MAX_ACCURACY_M = 2000f;
    /** Don't actively ask for a network fix more often than this. */
    static final long NET_REQUEST_MIN_INTERVAL_MS = 60_000;
    /** Inside a spoofing zone the chip re-locks to the fake signal, so don't reset constantly. */
    static final long RESET_COOLDOWN_MS = 180_000;
    /** A jump between consecutive GPS fixes faster than this (m/s) is impossible (> airliner). */
    static final float MAX_JUMP_SPEED_MPS = 300f;
    /** Periodic reset while spoofed (user setting): default and minimum interval. */
    static final int PERIODIC_DEFAULT_S = 60;
    static final int PERIODIC_MIN_S = 10;

    static final String CH_SERVICE = "guard";
    static final int ID_SERVICE = 1;

    // Read by MainActivity (same process).
    static volatile boolean running;
    static volatile boolean spoofed;
    static volatile String statusText = "Не запущено";

    private LocationManager lm;
    private NotificationManager nm;
    private boolean notifiedSpoofed;
    private Location lastNet;
    private Location lastGps;
    private String pendingJump;
    /** GPS fix waiting for a network fix to be compared against. */
    private Location pendingGps;
    private long lastNetRequest = -NET_REQUEST_MIN_INTERVAL_MS;
    private long lastReset = -RESET_COOLDOWN_MS;
    private int resetsThisEpisode;
    private String lastReason = "";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable periodic = new Runnable() {
        @Override public void run() {
            if (!running || !spoofed || !periodicOn(GuardService.this)) return;
            long iv = periodicMs(GuardService.this);
            long now = SystemClock.elapsedRealtime();
            if (now - lastReset >= iv - 500) {   // a detection may have just reset
                lastReset = now;
                resetGnss();
                resetsThisEpisode++;
                updateSpoofStatus();
            }
            handler.postDelayed(this, iv);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        lm = getSystemService(LocationManager.class);
        nm = getSystemService(NotificationManager.class);
        for (String old : new String[]{"status", "alert", "service"}) {
            nm.deleteNotificationChannel(old); // channels from earlier builds
        }
        NotificationChannel ch = new NotificationChannel(
                CH_SERVICE, "Стан захисту", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!running) {
            statusText = "Стежу за GPS";
            startForeground(ID_SERVICE, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            try {
                lm.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 0L, 0f, this, Looper.getMainLooper());
                running = true;
                log(this, "Захист запущено");
            } catch (SecurityException e) {
                log(this, "Немає дозволу на місцезнаходження: " + e.getMessage());
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_SIMULATE.equals(action)) simulateSpoof();
        else if (ACTION_REPOST.equals(action)) nm.notify(ID_SERVICE, buildNotification());
        else if (ACTION_SETTINGS.equals(action)) {
            handler.removeCallbacks(periodic);
            if (spoofed && periodicOn(this)) handler.postDelayed(periodic, periodicMs(this));
        } else if (ACTION_RESET_NOW.equals(action)) {
            resetGnss();
            log(this, "GPS скинуто вручну");
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(periodic);
        lm.removeUpdates(this);
        running = false;
        spoofed = false;
        statusText = "Не запущено";
        log(this, "Захист зупинено");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // --- Detection ---

    @Override
    public void onLocationChanged(Location l) {
        if (l.isMock()) return;
        String p = l.getProvider();
        if (LocationManager.NETWORK_PROVIDER.equals(p)) {
            if (l.hasAccuracy() && l.getAccuracy() <= NET_MAX_ACCURACY_M) lastNet = l;
        } else if (LocationManager.GPS_PROVIDER.equals(p)) {
            onGps(l);
        }
        // "fused" fixes are a blend of both, so they are not useful as evidence.
    }

    private void onGps(Location g) {
        String jump = jumpReason(lastGps, g);
        lastGps = g;
        if (netFresh()) {
            evaluate(g, lastNet);
        } else {
            if (jump != null) pendingJump = jump;
            pendingGps = g;
            requestNetworkFix();
        }
    }

    private static String jumpReason(Location prev, Location g) {
        if (prev == null) return null;
        double dt = (g.getElapsedRealtimeNanos() - prev.getElapsedRealtimeNanos()) / 1e9;
        if (dt <= 0 || dt > 600) return null;
        float d = g.distanceTo(prev);
        if (d > 1000 && d / dt > MAX_JUMP_SPEED_MPS) {
            return String.format(Locale.US, "GPS стрибнув на %.0f км за %.0f с", d / 1000, dt);
        }
        return null;
    }

    private boolean netFresh() {
        return lastNet != null && netAgeMs(lastNet) < NET_MAX_AGE_MS;
    }

    private static long netAgeMs(Location n) {
        return (SystemClock.elapsedRealtimeNanos() - n.getElapsedRealtimeNanos()) / 1_000_000L;
    }

    private void requestNetworkFix() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastNetRequest < NET_REQUEST_MIN_INTERVAL_MS) return;
        lastNetRequest = now;
        try {
            lm.getCurrentLocation(LocationManager.NETWORK_PROVIDER, null, getMainExecutor(), loc -> {
                if (!running) return;
                if (loc != null && loc.hasAccuracy() && loc.getAccuracy() <= NET_MAX_ACCURACY_M) {
                    lastNet = loc;
                    if (pendingGps != null) evaluate(pendingGps, loc);
                } else if (pendingJump != null) {
                    onSpoof(pendingJump + " (немає позиції за мережею для порівняння)");
                }
                pendingJump = null;
                pendingGps = null;
            });
        } catch (IllegalArgumentException | SecurityException e) {
            // Network provider missing/disabled: fall back to the jump check alone.
            if (pendingJump != null) onSpoof(pendingJump + " (визначення за мережею недоступне)");
            pendingJump = null;
            pendingGps = null;
        }
    }

    private void evaluate(Location g, Location n) {
        pendingJump = null;
        pendingGps = null;
        float d = g.distanceTo(n);
        float allowed = Math.max(MISMATCH_MIN_M, 3f * (g.getAccuracy() + n.getAccuracy()))
                + NET_AGE_SLACK_M_PER_S * (netAgeMs(n) / 1000f);
        if (d > allowed) {
            onSpoof(String.format(Locale.US, "GPS на %.0f км від позиції за мережею", d / 1000));
        } else if (spoofed) {
            spoofed = false;
            handler.removeCallbacks(periodic);
            setStatus("Стежу за GPS — знову все гаразд");
            log(this, "GPS знову збігається з позицією за мережею");
        }
    }

    private void onSpoof(String reason) {
        boolean firstHit = !spoofed;
        spoofed = true;
        lastReason = reason;
        if (firstHit) {
            resetsThisEpisode = 0;
            handler.removeCallbacks(periodic);
            if (periodicOn(this)) handler.postDelayed(periodic, periodicMs(this));
        }
        long now = SystemClock.elapsedRealtime();
        long cooldown = periodicOn(this) ? periodicMs(this) : RESET_COOLDOWN_MS;
        if (now - lastReset >= cooldown) {
            lastReset = now;
            resetGnss();
            resetsThisEpisode++;
            log(this, "СПУФІНГ: " + reason + " → GPS скинуто");
        }
        updateSpoofStatus();
    }

    private void updateSpoofStatus() {
        setStatus("⚠ GPS ненадійний: " + lastReason + "\nСкидань GPS: " + resetsThisEpisode
                + (periodicOn(this) ? " (кожні " + periodicMs(this) / 1000 + " с)" : ""));
    }

    static boolean periodicOn(Context c) {
        return prefs(c).getBoolean("periodic", false);
    }

    static long periodicMs(Context c) {
        return Math.max(PERIODIC_MIN_S, prefs(c).getInt("periodic_s", PERIODIC_DEFAULT_S)) * 1000L;
    }

    private void simulateSpoof() {
        // Fake GPS fix in Lima, Peru — exercises the full detection + reset path.
        Location g = new Location(LocationManager.GPS_PROVIDER);
        g.setLatitude(-12.037154);
        g.setLongitude(-77.040694);
        g.setAccuracy(9f);
        g.setTime(System.currentTimeMillis());
        g.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        log(this, "Імітація підробленої GPS-позиції (Ліма, Перу)");
        lastReset = -RESET_COOLDOWN_MS;          // let the test always reset
        lastNetRequest = -NET_REQUEST_MIN_INTERVAL_MS;
        lastNet = null;                          // force a fresh network fix to compare with
        onGps(g);
        lastGps = null;                          // don't let the fake fix affect jump checks
        // Once the network comparison has run, end the test so the real GPS isn't kept being reset.
        handler.postDelayed(() -> {
            if (!spoofed) return;
            spoofed = false;
            handler.removeCallbacks(periodic);
            setStatus("Стежу за GPS (тест завершено)");
            log(this, "Тест завершено");
        }, 5000);
    }

    // --- Action ---

    private void resetGnss() {
        String[] cmds = {"delete_aiding_data", "force_time_injection", "force_psds_injection"};
        for (String c : cmds) {
            try {
                boolean ok = lm.sendExtraCommand(LocationManager.GPS_PROVIDER, c, null);
                Log.i(TAG, "sendExtraCommand " + c + " -> " + ok);
            } catch (Exception e) {
                log(this, "Команда " + c + " не виконалась: " + e.getMessage());
            }
        }
    }

    // --- Notification ---

    /** Detailed status is for the app screen; the notification only says spoofing yes/no. */
    private void setStatus(String s) {
        statusText = s;
        if (running && spoofed != notifiedSpoofed) nm.notify(ID_SERVICE, buildNotification());
    }

    private Notification buildNotification() {
        notifiedSpoofed = spoofed;
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), flags);
        PendingIntent repost = PendingIntent.getService(this, 1,
                new Intent(this, GuardService.class).setAction(ACTION_REPOST), flags);
        return new Notification.Builder(this, CH_SERVICE)
                .setSmallIcon(spoofed ? android.R.drawable.stat_sys_warning : android.R.drawable.ic_menu_mylocation)
                .setContentTitle(spoofed ? "⚠ Спуфінг GPS активний" : "Спуфінгу GPS немає")
                .setContentIntent(open)
                .setDeleteIntent(repost)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .build();
    }

    // --- Storage ---

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("gpsguard", MODE_PRIVATE);
    }

    static synchronized void log(Context c, String msg) {
        Log.i(TAG, msg);
        String line = new SimpleDateFormat("dd.MM HH:mm:ss", Locale.US).format(new Date()) + "  " + msg;
        String all = line + "\n" + prefs(c).getString("log", "");
        String[] lines = all.split("\n");
        if (lines.length > 200) all = String.join("\n", java.util.Arrays.copyOf(lines, 200));
        prefs(c).edit().putString("log", all).apply();
    }
}
