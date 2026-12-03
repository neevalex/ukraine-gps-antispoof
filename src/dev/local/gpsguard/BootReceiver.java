package dev.local.gpsguard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Restarts the guard after reboot or app update, if the user had it switched on. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        if (!GuardService.prefs(c).getBoolean("enabled", false)) return;
        try {
            c.startForegroundService(new Intent(c, GuardService.class));
        } catch (Exception e) {
            GuardService.log(c, "Автозапуск не вдався: " + e.getMessage());
        }
    }
}
