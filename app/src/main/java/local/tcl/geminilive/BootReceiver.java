package local.tcl.geminilive;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "TvBootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            Log.i(TAG, "Received " + action + ", wakeEnabled=" + WakeWordService.isWakeEnabled(context));
            if (WakeWordService.isWakeEnabled(context)) {
                WakeWordService.sendAction(context, WakeWordService.ACTION_START);
            }
        }
    }
}
