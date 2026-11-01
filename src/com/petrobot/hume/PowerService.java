package com.petrobot.hume;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * Hume's accessibility switch, turned on by the user in the TV's Accessibility settings. It does
 * two things when asked from Hume: put the TV to sleep (Power Off, Sleep Timer) on TVs where device
 * admin is switched off, and close apps for Clean by pressing Force stop on each app's info page.
 *
 * <p>It also carries {@link ScreenWatch}, the one part that reads a screen: MovieBox Pro publishes
 * nothing about what it plays, so the titles on its Continue Watching row are taken from the cards
 * it draws itself, and a title opened from Hume is resumed by pressing CONTINUE on its own card.
 * Both happen only while MovieBox is the app in front.
 */
public class PowerService extends AccessibilityService {
    static PowerService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<String> queue = new ArrayList<>();
    private Runnable onDone;
    private int step;

    @Override
    protected void onServiceConnected() {
        instance = this;
        // A resume waiting on MovieBox starts from here: its screen may change before the first
        // event arrives, and the walk needs a service to read that screen with.
        ScreenWatch.attach(this);
        // MovieBox's cards change focus without its window changing, so ScreenWatch needs content
        // events; and it finds a card by the view id MovieBox gives it, which Android only reports
        // when asked. Both are set here as well as in res/xml/power_service.xml, which is only read
        // when the service starts: a TV that has already enabled Hume keeps the old settings.
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            int want = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            int have = info.eventTypes | info.flags;
            if ((have & want) != want) {
                info.eventTypes |= AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
                info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
                setServiceInfo(info);
            }
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        CharSequence pkg = e == null ? null : e.getPackageName();
        if (pkg != null && ScreenWatch.PKG.contentEquals(pkg)) ScreenWatch.screen(this);
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        instance = null;
        ScreenWatch.stop();
        super.onDestroy();
    }

    /** Screen off / sleep. Returns false when the service isn't on. */
    static boolean sleep() {
        PowerService s = instance;
        return s != null && android.os.Build.VERSION.SDK_INT >= 28 && s.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
    }

    /** Force-stops each app via its App info page, then returns to Hume and runs {@code done}. */
    static void forceStop(Context c, List<String> pkgs, Runnable done) {
        PowerService s = instance;
        if (s == null) {
            done.run();
            return;
        }
        s.queue.clear();
        s.queue.addAll(pkgs);
        s.onDone = done;
        s.next();
    }

    private void next() {
        if (queue.isEmpty()) {
            Intent home = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(home);
            if (onDone != null) handler.postDelayed(onDone, 300);
            onDone = null;
            return;
        }
        String pkg = queue.remove(0);
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_HISTORY));
        } catch (Exception e) {
            next();
            return;
        }
        step = 0;
        handler.postDelayed(this::pressForceStop, 900);
    }

    /** Presses "Force stop", then the confirmation "OK"; gives up on an app after a few tries. */
    private void pressForceStop() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        boolean clicked = false;
        if (root != null) {
            String[] labels = step == 0 ? new String[]{"Force stop", "FORCE STOP", "Force Stop"} : new String[]{"OK", "Ok"};
            for (String l : labels) {
                List<AccessibilityNodeInfo> found = root.findAccessibilityNodeInfosByText(l);
                for (AccessibilityNodeInfo n : found) {
                    AccessibilityNodeInfo t = n;
                    while (t != null && !t.isClickable()) t = t.getParent();
                    if (t != null && t.isEnabled() && t.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        clicked = true;
                        break;
                    }
                }
                if (clicked) break;
            }
        }
        if (clicked && step == 0) {
            step = 1;
            handler.postDelayed(this::pressForceStop, 600);
            return;
        }
        if (!clicked && step == 0 && retries++ < 3) {
            handler.postDelayed(this::pressForceStop, 500);
            return;
        }
        retries = 0;
        performGlobalAction(GLOBAL_ACTION_BACK);
        handler.postDelayed(this::next, 400);
    }

    private int retries;
}
