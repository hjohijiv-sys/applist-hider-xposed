package com.personal.applisthider;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.FileObserver;
import android.os.Handler;
import android.os.HandlerThread;

import java.io.File;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Watches the hidden-list directory for changes (inotify via FileObserver)
 * and reloads HiddenListStore.live without needing a reboot. Also sends
 * ACTION_PACKAGE_CHANGED for every package that was added to or removed from
 * the list, so launchers, Settings and the Play Store pick up the change
 * sooner instead of relying on their own next poll/cache invalidation.
 *
 * Watches the *directory*, not the file: tools like `sed -i` and most
 * editors write a new file and rename/swap it in, which would leave a
 * file-level observer attached to a now-stale inode.
 *
 * ActivityThread, UserHandle.of, Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND and
 * Context.sendBroadcastAsUser are hidden APIs (absent from the public
 * android.jar), so they are reached via reflection.
 */
final class HiddenListWatcher {

    private static final String TAG = "[AppListHider]";
    private static final long DEBOUNCE_MS = 400;

    /** Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND (@hide). */
    private static final int FLAG_RECEIVER_INCLUDE_BACKGROUND = 0x01000000;

    private static final int USER_SYSTEM = 0;

    private static FileObserver observer;
    private static Handler handler;
    private static Runnable pendingReload;

    private HiddenListWatcher() { }

    static void start() {
        try {
            File target = new File(HiddenListStore.LIST_PATH);
            File dir = target.getParentFile();
            if (dir == null) {
                XposedBridge.log(TAG + " watcher: no parent dir for " + HiddenListStore.LIST_PATH);
                return;
            }

            HandlerThread thread = new HandlerThread("AppListHiderWatcher");
            thread.start();
            handler = new Handler(thread.getLooper());

            String fileName = target.getName();
            int mask = FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO
                    | FileObserver.CREATE | FileObserver.DELETE;

            observer = new FileObserver(dir, mask) {
                @Override
                public void onEvent(int event, String path) {
                    if (path != null && !fileName.equals(path)) return;
                    scheduleReload();
                }
            };
            observer.startWatching();
            XposedBridge.log(TAG + " watching " + dir.getAbsolutePath() + " for changes");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " failed to start watcher: " + t);
        }
    }

    private static void scheduleReload() {
        if (pendingReload != null) handler.removeCallbacks(pendingReload);
        pendingReload = HiddenListWatcher::reloadAndNotify;
        handler.postDelayed(pendingReload, DEBOUNCE_MS);
    }

    private static void reloadAndNotify() {
        try {
            Set<String> before = HiddenListStore.live;
            HiddenListStore.reload("watcher");
            Set<String> after = HiddenListStore.live;

            Set<String> changed = new HashSet<>();
            for (String pkg : before) if (!after.contains(pkg)) changed.add(pkg);
            for (String pkg : after) if (!before.contains(pkg)) changed.add(pkg);

            XposedBridge.log(TAG + " list reloaded; " + after.size()
                    + " package(s), " + changed.size() + " changed");

            for (String pkg : changed) notifyPackageChanged(pkg);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " watcher reload error: " + t);
        }
    }

    /**
     * Mimics the ACTION_PACKAGE_CHANGED that PackageManagerService itself
     * sends. Receivers in system_server and other system processes assume
     * every extra PMS sets is present, and some do not null-check them:
     *  - EXTRA_CHANGED_COMPONENT_NAME_LIST missing: NPE in
     *    TransportManager.onPackageChanged (backup service) killed
     *    system_server (soft reboot).
     *  - user handle missing / UserHandle.ALL: com.android.phone's
     *    SmsPackageMonitor called replacePreferredActivity as user -1 and
     *    crashed.
     * So the intent goes to one concrete user (0) with the changed-components
     * list, DONT_KILL_APP, the user handle and the package uid. Extra keys are
     * string literals because the matching Intent constants are hidden from
     * the public SDK.
     */
    private static void notifyPackageChanged(String packageName) {
        try {
            Object activityThread = XposedHelpers.callStaticMethod(
                    Class.forName("android.app.ActivityThread"), "currentActivityThread");
            Context context = (Context) XposedHelpers.callMethod(
                    activityThread, "getSystemContext");

            Intent intent = new Intent(Intent.ACTION_PACKAGE_CHANGED);
            intent.setData(Uri.fromParts("package", packageName, null));
            intent.putExtra("android.intent.extra.changed_component_name_list",
                    new String[]{packageName});
            intent.putExtra("android.intent.extra.DONT_KILL_APP", true);
            intent.putExtra("android.intent.extra.user_handle", USER_SYSTEM);
            intent.addFlags(FLAG_RECEIVER_INCLUDE_BACKGROUND);

            // Best effort: receivers such as JobScheduler log and skip when
            // the uid is missing (-1). Looked up as system uid, which the
            // AppsFilter hook never hides packages from.
            try {
                Object uid = XposedHelpers.callMethod(
                        context.getPackageManager(), "getPackageUid", packageName, 0);
                if (uid instanceof Integer) {
                    intent.putExtra("android.intent.extra.UID", (Integer) uid);
                }
            } catch (Throwable ignored) { }

            Object userHandle = XposedHelpers.callStaticMethod(
                    Class.forName("android.os.UserHandle"), "of", USER_SYSTEM);
            XposedHelpers.callMethod(context, "sendBroadcastAsUser", intent, userHandle);

            XposedBridge.log(TAG + " broadcast ACTION_PACKAGE_CHANGED for " + packageName);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " broadcast error for " + packageName + ": " + t);
        }
    }
}
