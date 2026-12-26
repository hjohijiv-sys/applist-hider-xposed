package com.personal.applisthider;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.FileObserver;
import android.os.Handler;
import android.os.HandlerThread;

import java.io.File;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Watches the hidden-list directory for changes (inotify via FileObserver)
 * and reloads HiddenListStore.live without needing a reboot. It also tells
 * the system about packages that were just hidden or revealed, so launchers,
 * Settings and the Play Store update without waiting for their own refresh.
 *
 * Watches the *directory*, not the file: tools like `sed -i` and most
 * editors write a new file and rename/swap it in, which would leave a
 * file-level observer attached to a now-stale inode.
 *
 * ActivityThread, UserHandle.of, Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND and
 * Context.sendBroadcastAsUser are hidden APIs (absent from the public
 * android.jar), so they are reached via reflection.
 *
 * Why two different broadcasts:
 *  - Revealed package: ACTION_PACKAGE_CHANGED. LauncherAppsService forwards it
 *    to launchers as onPackageChanged, and since the package is visible again
 *    the launcher re-adds its icon.
 *  - Hidden package: ACTION_PACKAGE_CHANGED is useless for launchers, because
 *    LauncherAppsService drops onPackageChanged when
 *    filterAppAccess(package, launcherUid) is true, which is exactly what the
 *    AppsFilter hook makes true. (Symptom: the icon stayed, and tapping it
 *    said "The app isn't installed".) Removals take another path:
 *    ACTION_PACKAGE_REMOVED_INTERNAL, a system-only protected broadcast that
 *    LauncherAppsService turns into onPackageRemoved with no visibility check
 *    when EXTRA_VISIBILITY_ALLOW_LIST is absent. Unlike ACTION_PACKAGE_REMOVED
 *    it does not trigger ActivityManager's uninstall cleanup (kill, URI grants
 *    and so on) nor other receivers' uninstall handling.
 */
final class HiddenListWatcher {

    private static final String TAG = "[AppListHider]";
    private static final long DEBOUNCE_MS = 400;

    /** Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND (@hide). */
    private static final int FLAG_RECEIVER_INCLUDE_BACKGROUND = 0x01000000;

    private static final String ACTION_PACKAGE_REMOVED_INTERNAL =
            "android.intent.action.PACKAGE_REMOVED_INTERNAL";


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
                    XposedBridge.log(TAG + " watcher event received: mask=0x"
                            + Integer.toHexString(event) + " path=" + path);
                    if (path != null && !fileName.equals(path)) {
                        XposedBridge.log(TAG + " watcher event ignored: unexpected path=" + path);
                        return;
                    }
                    scheduleReload(event, path);
                }
            };
            observer.startWatching();
            XposedBridge.log(TAG + " watching " + dir.getAbsolutePath() + " for changes");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " failed to start watcher: " + t);
        }
    }

    private static void scheduleReload(int event, String path) {
        if (handler == null) {
            XposedBridge.log(TAG + " watcher schedule failed: handler is null");
            return;
        }
        boolean replaced = pendingReload != null;
        if (replaced) handler.removeCallbacks(pendingReload);
        pendingReload = HiddenListWatcher::reloadAndNotify;
        boolean posted = handler.postDelayed(pendingReload, DEBOUNCE_MS);
        XposedBridge.log(TAG + " watcher reload scheduled: event=0x"
                + Integer.toHexString(event) + " path=" + path
                + " debounceMs=" + DEBOUNCE_MS
                + " replacedPending=" + replaced + " handlerPost=" + posted);
    }

    private static void reloadAndNotify() {
        XposedBridge.log(TAG + " watcher reload started on "
                + Thread.currentThread().getName());
        try {
            Set<String> before = HiddenListStore.live;
            XposedBridge.log(TAG + " watcher reload reading list; previousCount="
                    + (before == null ? -1 : before.size()));
            boolean loaded = HiddenListStore.reload("watcher");
            XposedBridge.log(TAG + " watcher reload read finished: loaded=" + loaded);
            if (!loaded) {
                XposedBridge.log(TAG + " watcher reload failed; retaining the last "
                        + "known-good hidden list and skipping package notifications");
                return;
            }
            Set<String> after = HiddenListStore.live;
            XposedBridge.log(TAG + " watcher reload list accepted: packageCount="
                    + (after == null ? -1 : after.size()));
            HiderModule.refreshHiddenAppOpsUidSnapshot("HiddenListWatcher");
            HiderModule.reconcileHiddenNetworkPolicies("HiddenListWatcher");
            XposedBridge.log(TAG + " watcher AppOps UID snapshot refresh finished");

            Set<String> newlyHidden = new HashSet<>(after);
            newlyHidden.removeAll(before);
            Set<String> newlyVisible = new HashSet<>(before);
            newlyVisible.removeAll(after);

            XposedBridge.log(TAG + " list reloaded; " + after.size()
                    + " package(s), " + newlyHidden.size() + " hidden, "
                    + newlyVisible.size() + " revealed");

            for (String pkg : newlyHidden) {
                notifyLaunchersPackageGone(pkg);
                notifyPackageChanged(pkg);
            }
            for (String pkg : newlyVisible) {
                notifyPackageChanged(pkg);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " watcher reload error: " + t);
        }
    }

    private static Context systemContext() throws Throwable {
        Object activityThread = XposedHelpers.callStaticMethod(
                Class.forName("android.app.ActivityThread"), "currentActivityThread");
        return (Context) XposedHelpers.callMethod(activityThread, "getSystemContext");
    }

    /**
     * Returns IDs of every existing user in which this package is installed.
     * This runs in system_server, so the hidden package remains queryable even
     * while AppList Hider filters it from ordinary callers.
     */
    private static List<Integer> installedUserIds(Context context, String packageName)
            throws Throwable {
        Object userManager = context.getSystemService(Context.USER_SERVICE);
        Object users = XposedHelpers.callMethod(userManager, "getUsers");
        if (!(users instanceof List)) {
            throw new IllegalStateException("UserManager.getUsers() returned "
                    + (users == null ? "null" : users.getClass().getName()));
        }

        List<Integer> installed = new java.util.ArrayList<>();
        for (Object userInfo : (List<?>) users) {
            int userId = XposedHelpers.getIntField(userInfo, "id");
            try {
                Object uid = XposedHelpers.callMethod(context.getPackageManager(),
                        "getPackageUidAsUser", packageName, 0, userId);
                if (uid instanceof Integer && (Integer) uid >= 0) {
                    installed.add(userId);
                }
            } catch (Throwable notInstalledForThisUser) {
                // NameNotFoundException means the package is not installed for this user.
            }
        }
        return installed;
    }

    /** Attach the UID belonging to the specific recipient user. */
    private static boolean putPackageUid(Context context, Intent intent,
                                         String packageName, int userId) {
        try {
            Object uid = XposedHelpers.callMethod(context.getPackageManager(),
                    "getPackageUidAsUser", packageName, 0, userId);
            if (uid instanceof Integer && (Integer) uid >= 0) {
                intent.putExtra("android.intent.extra.UID", (Integer) uid);
                return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private static void sendToUser(Context context, Intent intent, int userId) throws Throwable {
        Object userHandle = XposedHelpers.callStaticMethod(
                Class.forName("android.os.UserHandle"), "of", userId);
        XposedHelpers.callMethod(context, "sendBroadcastAsUser", intent, userHandle);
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
     * So each intent goes to one concrete user where the package is installed,
     * with the changed-components list, DONT_KILL_APP, that user's handle and
     * that user's package uid. Extra keys are
     * string literals because the matching Intent constants are hidden from
     * the public SDK.
     */
    private static void notifyPackageChanged(String packageName) {
        try {
            Context context = systemContext();
            List<Integer> userIds = installedUserIds(context, packageName);
            for (int userId : userIds) {
                Intent intent = new Intent(Intent.ACTION_PACKAGE_CHANGED);
                intent.setData(Uri.fromParts("package", packageName, null));
                intent.putExtra("android.intent.extra.changed_component_name_list",
                        new String[]{packageName});
                intent.putExtra("android.intent.extra.DONT_KILL_APP", true);
                intent.putExtra("android.intent.extra.user_handle", userId);
                intent.addFlags(FLAG_RECEIVER_INCLUDE_BACKGROUND);
                if (!putPackageUid(context, intent, packageName, userId)) continue;

                sendToUser(context, intent, userId);
                XposedBridge.log(TAG + " broadcast ACTION_PACKAGE_CHANGED for "
                        + packageName + " user=" + userId);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " broadcast error for " + packageName + ": " + t);
        }
    }

    /**
     * Makes LauncherAppsService call onPackageRemoved for each user in which
     * the package is installed. No EXTRA_VISIBILITY_ALLOW_LIST is set, which
     * LauncherAppsService treats as "every listener may be told" for that
     * user. REPLACING is explicitly false (when true, the service skips
     * onPackageRemoved and treats it as an update).
     *
     * Side effect worth knowing: launchers handle onPackageRemoved like an
     * uninstall, so a home-screen shortcut to this app is deleted and does not
     * come back when the package is revealed again (the app-drawer icon does).
     */
    private static void notifyLaunchersPackageGone(String packageName) {
        try {
            Context context = systemContext();
            List<Integer> userIds = installedUserIds(context, packageName);
            for (int userId : userIds) {
                Intent intent = new Intent(ACTION_PACKAGE_REMOVED_INTERNAL);
                intent.setData(Uri.fromParts("package", packageName, null));
                intent.putExtra("android.intent.extra.user_handle", userId);
                intent.putExtra("android.intent.extra.REPLACING", false);
                intent.addFlags(FLAG_RECEIVER_INCLUDE_BACKGROUND);
                if (!putPackageUid(context, intent, packageName, userId)) continue;

                sendToUser(context, intent, userId);
                XposedBridge.log(TAG + " broadcast PACKAGE_REMOVED_INTERNAL for "
                        + packageName + " user=" + userId);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " launcher notify error for " + packageName + ": " + t);
        }
    }
}
