package local.tcl.geminilive;

import android.accessibilityservice.AccessibilityService;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

public class TvPowerAccessibilityService extends AccessibilityService {
    private static final String TAG = "TvPowerA11y";
    private static volatile TvPowerAccessibilityService instance;

    public static boolean isAvailable() {
        return instance != null;
    }

    public static boolean performPowerOff() {
        TvPowerAccessibilityService svc = instance;
        if (svc == null) {
            Log.w(TAG, "TvPowerAccessibilityService not connected");
            return false;
        }
        try {
            boolean ok = svc.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
            Log.i(TAG, "performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) -> " + ok);
            return ok;
        } catch (Throwable t) {
            Log.e(TAG, "performPowerOff failed", t);
            return false;
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "TvPowerAccessibilityService connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Intentionally empty: zero UI reading, zero key filtering
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (instance == this) {
            instance = null;
        }
        Log.i(TAG, "TvPowerAccessibilityService destroyed");
    }
}
