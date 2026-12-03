package dev.local.gpsguard;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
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

        // Header meme
        try (java.io.InputStream in = getAssets().open("header.jpg")) {
            ImageView header = new ImageView(this);
            header.setImageBitmap(BitmapFactory.decodeStream(in));
            header.setAdjustViewBounds(true);
            header.setScaleType(ImageView.ScaleType.FIT_CENTER);
            header.setContentDescription("Бачу перешкоди — не бачу цілі");
            header.setPadding(0, 0, 0, pad / 2);
            // 75% of the screen width, centered
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    getResources().getDisplayMetrics().widthPixels * 3 / 4, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
            col.addView(header, lp);
        } catch (java.io.IOException ignored) {
        }

        TextView title = text(col, "GPS Guard", 24, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);

        TextView about = text(col, "Порівнює GPS-координати з позицією за Wi-Fi/мобільною мережею. "
                + "Коли GPS явно підмінено (спуфінг), скидає GPS-чип, щоб він швидко відновився "
                + "після виходу із зони. Використовує лише координати, які вже запитують інші "
                + "застосунки, — без додаткової витрати батареї.", 14, 0xFFAAAAAA);
        about.setPadding(0, pad / 2, 0, pad);

        status = text(col, "", 16, Color.WHITE);
        status.setPadding(0, 0, 0, pad);

        toggle = button(col, "", v -> {
            boolean on = !GuardService.running;
            GuardService.prefs(this).edit().putBoolean("enabled", on).apply();
            if (on) {
                if (!ensurePermissions()) return;
                startForegroundService(new Intent(this, GuardService.class));
            } else {
                stopService(new Intent(this, GuardService.class));
            }
            h.postDelayed(this::refresh, 300);
        });
        button(col, "Скинути GPS зараз", v -> serviceAction(GuardService.ACTION_RESET_NOW));
        button(col, "Дозволи…", v -> ensurePermissions());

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

        TextView logTitle = text(col, "Журнал подій", 14, Color.WHITE);
        logTitle.setTypeface(Typeface.DEFAULT_BOLD);
        logTitle.setPadding(0, pad, 0, pad / 2);

        logView = text(col, "", 12, 0xFFBBBBBB);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);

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
        }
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
        if (!ensurePermissions()) return;
        GuardService.prefs(this).edit().putBoolean("enabled", true).apply();
        startForegroundService(new Intent(this, GuardService.class).setAction(action));
        h.postDelayed(this::refresh, 500);
    }

    /** Returns true when everything needed is already granted; otherwise asks for the next missing piece. */
    private boolean ensurePermissions() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        && !GuardService.prefs(this).getBoolean("asked_notif", false)) {
            GuardService.prefs(this).edit().putBoolean("asked_notif", true).apply();
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.POST_NOTIFICATIONS}, 1);
            return false;
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            // Android only allows "Allow all the time" from the app's settings page.
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
            status.setText("Відкрийте Дозволи → Місцезнаходження → «Дозволити завжди», потім поверніться.");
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

    private void refresh() {
        String perms = checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                == PackageManager.PERMISSION_GRANTED ? "" : "\n(потрібен доступ до місцезнаходження «Дозволити завжди»)";
        status.setText((GuardService.running ? "● " : "○ ") + GuardService.statusText + perms);
        status.setTextColor(GuardService.spoofed ? 0xFFFFB020 : Color.WHITE);
        toggle.setText(GuardService.running ? "Зупинити захист" : "Запустити захист");
        logView.setText(GuardService.prefs(this).getString("log", "(порожньо)"));
    }

    @Override protected void onResume() { super.onResume(); h.post(tick); }
    @Override protected void onPause() { h.removeCallbacks(tick); super.onPause(); }
}
