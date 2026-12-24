package com.firedeck.home;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

public class HomeGuardService extends AccessibilityService {
    private static final String TAG = "FireDeckHomeGuard";
    private static volatile HomeGuardService instance;
    private static volatile long pausedUntilMs = 0L;
    private static volatile boolean guardEnabled = true;
    private long lastRedirectMs = 0L;

    public static HomeGuardService getInstance() {
        return instance;
    }

    public static void pauseGuard(long durationMs) {
        pausedUntilMs = SystemClock.elapsedRealtime() + durationMs;
    }

    public static boolean isPaused() {
        return SystemClock.elapsedRealtime() < pausedUntilMs;
    }

    public static void setGuardEnabled(boolean enabled) {
        guardEnabled = enabled;
    }

    public static boolean isGuardEnabled() {
        return guardEnabled;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "HomeGuardService connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!guardEnabled) return;
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkgCs = event.getPackageName();
        if (pkgCs == null) return;
        String pkg = pkgCs.toString();

        if (!"com.amazon.tv.launcher".equals(pkg)) return;

        long now = SystemClock.elapsedRealtime();
        if (now < pausedUntilMs) return;
        if (now - lastRedirectMs < 350) return;

        lastRedirectMs = now;
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            startActivity(i);
        } catch (Exception e) {
            Log.w(TAG, "Redirect failed: " + e.getMessage());
        }
    }

    @Override
    public void onInterrupt() {}

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    public boolean performHome() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            startActivity(i);
            return true;
        } catch (Exception e) {
            return performGlobalAction(GLOBAL_ACTION_HOME);
        }
    }

    public boolean performBack() {
        return performGlobalAction(GLOBAL_ACTION_BACK);
    }
}
