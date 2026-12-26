package com.personal.applisthider;

import android.os.FileObserver;
import android.os.Handler;
import android.os.HandlerThread;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XposedBridge;

/**
 * Injection-only one-shot trigger for exercising the real AMS killUid
 * implementation with USER_ALL. A root-created request file is consumed by
 * this system_server-side watcher; no production enforcement path is changed.
 *
 * Request format: one decimal appId followed by an optional newline.
 */
final class KillUidTestTrigger {
    private static final String TAG = "[AppListHider]";
    private static final String DIRECTORY = "/data/system/applist-hider/test";
    private static final String REQUEST_NAME = "killuid-user-all.request";
    private static final String PERMISSION_CHANGE_REQUEST_NAME =
            "killuid-permission-change.request";
    private static final String KILL_PACKAGE_DEPENDENTS_REQUEST_NAME =
            "kill-package-dependents.request";
    private static final int WATCH_MASK = FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO;

    private static final AtomicBoolean processing = new AtomicBoolean(false);
    private static Handler handler;
    private static FileObserver observer;

    private KillUidTestTrigger() { }

    static void start(Set<String> hidden) {
        try {
            File directory = new File(DIRECTORY);
            if (!directory.isDirectory() && !directory.mkdir()) {
                XposedBridge.log(TAG + " USER_ALL test watcher not started: test directory unavailable");
                return;
            }

            HandlerThread thread = new HandlerThread("AppListHiderKillUidTest");
            thread.start();
            handler = new Handler(thread.getLooper());

            observer = new FileObserver(directory, WATCH_MASK) {
                @Override
                public void onEvent(int event, String path) {
                    Handler target = handler;
                    if (target == null || path == null) return;
                    if (REQUEST_NAME.equals(path)) {
                        target.post(() -> consumeRequest(hidden));
                    } else if (PERMISSION_CHANGE_REQUEST_NAME.equals(path)) {
                        target.post(() -> consumeActionRequest(
                                PERMISSION_CHANGE_REQUEST_NAME, hidden, true));
                    } else if (KILL_PACKAGE_DEPENDENTS_REQUEST_NAME.equals(path)) {
                        target.post(() -> consumeActionRequest(
                                KILL_PACKAGE_DEPENDENTS_REQUEST_NAME, hidden, false));
                    }
                }
            };
            observer.startWatching();
            XposedBridge.log(TAG + " USER_ALL test watcher ready at "
                    + DIRECTORY + "/" + REQUEST_NAME);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " USER_ALL test watcher failed to start: " + t);
        }
    }

    /**
     * Consumes an explicit one-shot request for one of the other Section 9.5
     * kill paths. The file must contain only the word "run".
     */
    private static void consumeActionRequest(
            String requestName, Set<String> hidden, boolean permissionChange) {
        if (!processing.compareAndSet(false, true)) return;
        try {
            File request = new File(DIRECTORY, requestName);
            if (!request.isFile()) return;

            String value;
            try (BufferedReader reader = new BufferedReader(new FileReader(request))) {
                value = reader.readLine();
                String extra = reader.readLine();
                if (extra != null && !extra.trim().isEmpty()) {
                    XposedBridge.log(TAG + " " + requestName
                            + " rejected: expected exactly one 'run' line");
                    request.delete();
                    return;
                }
            }
            if (!request.delete()) {
                XposedBridge.log(TAG + " " + requestName
                        + " rejected: could not consume request file");
                return;
            }
            if (value == null || !"run".equals(value.trim())) {
                XposedBridge.log(TAG + " " + requestName
                        + " rejected: expected the word 'run'");
                return;
            }

            XposedBridge.log(TAG + " " + requestName + " accepted");
            if (permissionChange) {
                HiderModule.runPermissionChangeKillTest(hidden);
            } else {
                HiderModule.runKillPackageDependentsTest(hidden);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " " + requestName + " failed: " + t);
        } finally {
            processing.set(false);
        }
    }

    private static void consumeRequest(Set<String> hidden) {
        if (!processing.compareAndSet(false, true)) return;
        try {
            File request = new File(DIRECTORY, REQUEST_NAME);
            if (!request.isFile()) return;

            String value;
            try (BufferedReader reader = new BufferedReader(new FileReader(request))) {
                value = reader.readLine();
                String extra = reader.readLine();
                if (extra != null && !extra.trim().isEmpty()) {
                    XposedBridge.log(TAG + " USER_ALL test request rejected: expected one appId");
                    request.delete();
                    return;
                }
            }

            // Consume before invoking AMS so an observer event cannot replay it.
            if (!request.delete()) {
                XposedBridge.log(TAG + " USER_ALL test request rejected: could not consume marker");
                return;
            }

            if (value == null || !value.trim().matches("[0-9]{1,5}")) {
                XposedBridge.log(TAG + " USER_ALL test request rejected: invalid appId");
                return;
            }

            int appId = Integer.parseInt(value.trim());
            if (appId <= 0 || appId >= 100000) {
                XposedBridge.log(TAG + " USER_ALL test request rejected: out-of-range appId="
                        + appId);
                return;
            }

            XposedBridge.log(TAG + " USER_ALL test request accepted for appId=" + appId);
            HiderModule.runUserAllKillUidTest(appId, hidden);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " USER_ALL test request failed: " + t);
        } finally {
            processing.set(false);
        }
    }
}
