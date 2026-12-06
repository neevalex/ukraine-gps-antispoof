package dev.local.gpsguard;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

public class MainActivity extends Activity {

    private TextView status;
    private ImageView header;
    private Bitmap imgOk;
    private Bitmap imgSpoofed;
    private Boolean headerShowsSpoofed;   // null until first drawn
    private TextView logView;
    private Button toggle;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() { refresh(); h.postDelayed(this, 2000); }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(pad, pad, pad, pad);

        // Header meme: one picture while GPS is fine, another while it is being spoofed.
        imgOk = loadAsset("gps_ok.jpg");
        imgSpoofed = loadAsset("gps_spoofed.jpg");
        header = new ImageView(this);
        header.setAdjustViewBounds(true);
        header.setScaleType(ImageView.ScaleType.FIT_CENTER);
        header.setPadding(0, 0, 0, pad / 2);
        // 75% of the screen width, centered
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                getResources().getDisplayMetrics().widthPixels * 3 / 4, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        col.addView(header, lp);

        status = text(col, "", 16, Color.WHITE);
        status.setPadding(0, pad / 2, 0, pad);
        // When a permission is missing the status line says so; tapping it fixes it.
        status.setOnClickListener(v -> { if (missingPermission() != null) ensurePermissions(true); });

        toggle = button(col, "", v -> {
            boolean on = !GuardService.running;
            GuardService.prefs(this).edit().putBoolean("enabled", on).apply();
            if (on) {
                if (!ensurePermissions(true)) return;
                startForegroundService(new Intent(this, GuardService.class));
            } else {
                stopService(new Intent(this, GuardService.class));
            }
            h.postDelayed(this::refresh, 300);
        });
        button(col, "Скинути GPS зараз", v -> serviceAction(GuardService.ACTION_RESET_NOW));

        // --- Periodic reset while spoofed ---
        Switch periodic = new Switch(this);
        periodic.setText("Скидати GPS періодично, поки триває спуфінг");
        periodic.setTextColor(Color.WHITE);
        periodic.setTextSize(15);
        periodic.setPadding(0, pad, 0, 0);
        periodic.setChecked(GuardService.periodicOn(this));
        col.addView(periodic);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView every = new TextView(this);
        every.setText("Кожні ");
        every.setTextColor(Color.WHITE);
        every.setTextSize(15);
        row.addView(every);
        EditText seconds = new EditText(this);
        seconds.setInputType(InputType.TYPE_CLASS_NUMBER);
        seconds.setEms(4);
        seconds.setTextColor(Color.WHITE);
        seconds.setText(String.valueOf(GuardService.periodicMs(this) / 1000));
        row.addView(seconds);
        TextView sec = new TextView(this);
        sec.setText(" с");
        sec.setTextColor(Color.WHITE);
        sec.setTextSize(15);
        row.addView(sec);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        col.addView(row);

        text(col, "Мінімум " + GuardService.PERIODIC_MIN_S + " с. Після кожного скидання GPS шукає "
                + "супутники з нуля (~30 с), тож надто часті скидання заважають отримати позицію. "
                + "Рекомендовано 60 с і більше. Коли вимкнено — одне скидання на виявлення, "
                + "не частіше ніж раз на 3 хв.", 12, 0xFF888888);

        periodic.setOnCheckedChangeListener((v, on) -> {
            GuardService.prefs(this).edit().putBoolean("periodic", on).apply();
            notifyService();
        });
        seconds.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable e) {
                int v;
                try { v = Integer.parseInt(e.toString().trim()); } catch (NumberFormatException ex) { return; }
                if (v < GuardService.PERIODIC_MIN_S) return;   // wait until the user finishes typing
                GuardService.prefs(MainActivity.this).edit().putInt("periodic_s", v).apply();
                notifyService();
            }
        });
        seconds.setOnFocusChangeListener((v, has) -> {
            if (!has) seconds.setText(String.valueOf(GuardService.periodicMs(this) / 1000)); // show clamped value
        });

        TextView logTitle = text(col, "▸ Журнал подій", 14, Color.WHITE);
        logTitle.setTypeface(Typeface.DEFAULT_BOLD);
        logTitle.setPadding(0, pad, 0, pad / 2);

        logView = text(col, "", 12, 0xFFBBBBBB);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logView.setVisibility(View.GONE);   // collapsed by default
        logTitle.setOnClickListener(v -> {
            boolean show = logView.getVisibility() != View.VISIBLE;
            logView.setVisibility(show ? View.VISIBLE : View.GONE);
            logTitle.setText((show ? "▾" : "▸") + " Журнал подій");
        });

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.BLACK);
        scroll.setFillViewport(true);
        scroll.addView(col);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        getWindow().getDecorView().setBackgroundColor(Color.BLACK);
        setContentView(scroll);

        // Test hook for adb: am start -n dev.local.gpsguard/.MainActivity --ez simulate true
        if (getIntent().getBooleanExtra("simulate", false)) {
            serviceAction(GuardService.ACTION_SIMULATE);
        } else if (b == null) {
            checkOnLaunch();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra("simulate", false)) serviceAction(GuardService.ACTION_SIMULATE);
    }

    /** On launch: ask for whatever access is missing; if all is fine, resume the guard if it was on. */
    private void checkOnLaunch() {
        if (ensurePermissions(false)
                && GuardService.prefs(this).getBoolean("enabled", false) && !GuardService.running) {
            startForegroundService(new Intent(this, GuardService.class));
            h.postDelayed(this::refresh, 300);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        // Location granted -> continue straight to the next missing piece (background access).
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            ensurePermissions(false);
        }
        refresh();
    }

    /** Human-readable description of the first missing permission, or null when all is granted. */
    private String missingPermission() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return "Немає доступу до місцезнаходження — торкніться тут, щоб надати";
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return "Потрібен доступ до місцезнаходження «Дозволити завжди» — торкніться тут";
        }
        return null;
    }

    private TextView text(LinearLayout parent, String s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        parent.addView(t);
        return t;
    }

    private Button button(LinearLayout parent, String label, View.OnClickListener l) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setOnClickListener(l);
        parent.addView(btn);
        return btn;
    }

    private void notifyService() {
        if (GuardService.running) {
            startForegroundService(new Intent(this, GuardService.class).setAction(GuardService.ACTION_SETTINGS));
        }
    }

    private void serviceAction(String action) {
        if (!ensurePermissions(true)) return;
        GuardService.prefs(this).edit().putBoolean("enabled", true).apply();
        startForegroundService(new Intent(this, GuardService.class).setAction(action));
        h.postDelayed(this::refresh, 500);
    }

    /**
     * Returns true when everything needed is already granted; otherwise asks for the next missing
     * piece. Automatic (launch) checks open the system settings page only once, so a user who
     * declined isn't sent there on every launch; taps ({@code userInitiated}) always do.
     */
    private boolean ensurePermissions(boolean userInitiated) {
        SharedPreferences p = GuardService.prefs(this);
        boolean fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean notif = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        if (!fine || (!notif && !p.getBoolean("asked_notif", false))) {
            boolean askedBefore = p.getBoolean("asked_fine", false);
            p.edit().putBoolean("asked_notif", true).putBoolean("asked_fine", true).apply();
            if (!fine && askedBefore && userInitiated
                    && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)) {
                openAppSettings();   // denied for good: the system dialog no longer appears
            } else {
                requestPermissions(new String[]{
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                        Manifest.permission.POST_NOTIFICATIONS}, 1);
            }
            return fine;
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            // Android only allows "Allow all the time" from the app's settings page.
            if (userInitiated || !p.getBoolean("asked_bg", false)) {
                p.edit().putBoolean("asked_bg", true).apply();
                openAppSettings();
            }
            return false;
        }
        // Exempt from battery optimization so Android never stops the guard (asked once).
        PowerManager pm = getSystemService(PowerManager.class);
        if (!pm.isIgnoringBatteryOptimizations(getPackageName())
                && !GuardService.prefs(this).getBoolean("asked_battery", false)) {
            GuardService.prefs(this).edit().putBoolean("asked_battery", true).apply();
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.fromParts("package", getPackageName(), null)));
        }
        return true;
    }

    private void openAppSettings() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", getPackageName(), null)));
    }

    private Bitmap loadAsset(String name) {
        try (java.io.InputStream in = getAssets().open(name)) {
            return BitmapFactory.decodeStream(in);
        } catch (java.io.IOException e) {
            return null;
        }
    }

    private void refresh() {
        boolean spoofedNow = GuardService.spoofed;
        if (headerShowsSpoofed == null || headerShowsSpoofed != spoofedNow) {
            headerShowsSpoofed = spoofedNow;
            header.setImageBitmap(spoofedNow ? imgSpoofed : imgOk);
            header.setContentDescription(spoofedNow
                    ? "Бачу перешкоди — не бачу цілі" : "Все добре. GPS працює.");
        }
        // "All good" is only a claim the app can make while the guard is actually watching.
        header.setAlpha(GuardService.running ? 1f : 0.35f);
        String missing = missingPermission();
        status.setText((GuardService.running ? "● " : "○ ") + GuardService.statusText
                + (missing != null ? "\n⚠ " + missing : ""));
        status.setTextColor(GuardService.spoofed || missing != null ? 0xFFFFB020 : Color.WHITE);
        toggle.setText(GuardService.running ? "Зупинити захист" : "Запустити захист");
        logView.setText(GuardService.prefs(this).getString("log", "(порожньо)"));
    }

    @Override protected void onResume() { super.onResume(); h.post(tick); }
    @Override protected void onPause() { h.removeCallbacks(tick); super.onPause(); }
}
