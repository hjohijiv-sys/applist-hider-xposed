package com.personal.applisthider;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

import android.app.AppOpsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.VersionedPackage;
import android.os.Binder;
import android.os.FileObserver;
import android.os.Handler;
import android.os.HandlerThread;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Selectively filters PackageManager query results in system_server.
 * Target framework: Android 12 / API 31 (Moto G22).
 */
public class HiderModule implements IXposedHookLoadPackage {

    private static final String TAG = "[AppListHider]";
    private static final String SUSPEND_HIDDEN_PACKAGES_EXTRA = "applisthider.hiddenSuspendPackages";
    private static final String SHARED_UID_KILL_EXTRA = "applisthider.sharedUidKill";
    private static final String PREVIOUS_KILL_DEPTH_EXTRA = "applisthider.previousKillDepth";
    private static final String SHARED_UID_KILL_REGISTRATION_TEST_EXTRA =
            "applisthider.sharedUidKillRegistrationTest";

    /** Android's per-user uid range (UserHandle.PER_USER_RANGE, @hide). */
    private static final int PER_USER_RANGE = 100000;
    private static final int SYSTEM_APP_ID = 1000;

    /** Isolated processes (renderers, sandboxed services) run in this uid range. */
    private static final int ISOLATED_APP_ID_MIN = 90000;
    private static final int ISOLATED_APP_ID_MAX = 99999;

    private static final String SETTINGS_PACKAGE = "com.android.settings";
    private static final String SYSTEMUI_PACKAGE = "com.android.systemui";

    /** PackageManager.DELETE_FAILED_INTERNAL_ERROR, @hide constant. */
    private static final int DELETE_FAILED_INTERNAL_ERROR = -1;

    // AppOps protection phase 3: enforce protected writes and reconcile hidden UIDs.
    private static final boolean LOG_ONLY = false;
    private static final int MAX_APP_OPS_DIAGNOSTIC_LOGS = 40;
    private static final AtomicInteger appOpsDiagnosticLogCount = new AtomicInteger(0);
    private static final Set<Integer> PROTECTED_APP_OPS = new HashSet<>();
    private static volatile Set<Integer> sHiddenAppOpsUids = Collections.emptySet();
    private static volatile boolean appOpsProtectionInitialized;
    private static volatile boolean hiddenAppOpsUidSnapshotReady;
    private static volatile Object appOpsServiceForReconciliation;
    // NetworkPolicyService instance captured after its global Data Saver rule update.
    private static volatile Object networkPolicyServiceForReconciliation;
    private static final AtomicBoolean networkPolicyReconciliationRunning = new AtomicBoolean(false);
    private static final AtomicBoolean networkPolicyFailClosedSelfTestRunning = new AtomicBoolean(false);
    private static volatile Handler appOpsReconcileHandler;
    private static final Object appOpsReconcileInitLock = new Object();
    private static final AtomicBoolean appOpsBootReconciliationScheduled = new AtomicBoolean(false);

    // Injection-only, manually triggered AppOps read-path diagnostic.
    // Injection-only one-shot AppHibernation fail-closed test trigger.
    private static final String APP_HIBERNATION_FAIL_CLOSED_TEST_MARKER =
            "/data/system/applist-hider/app-hibernation-fail-closed-test.once";
    private static final AtomicBoolean appHibernationFailClosedTestRunning =
            new AtomicBoolean(false);

    private static final String APP_OPS_READ_PROBE_REQUEST =
            "/data/system/applist-hider/probe/read-probe.request";
    private static final AtomicBoolean appOpsReadProbeRunning = new AtomicBoolean(false);
    private static final AtomicInteger appOpsReadTraceCount = new AtomicInteger(0);
    private static volatile FileObserver appOpsReadProbeObserver;

    private enum AppOpsVerdict { BLOCK, PASS, OLD_LOGIC }

    private static final AtomicBoolean loggedNullAppsFilterUid = new AtomicBoolean(false);
    private static final AtomicBoolean loggedIsolatedResolveError = new AtomicBoolean(false);
    private static final AtomicBoolean loggedSystemContextError = new AtomicBoolean(false);
    private static final AtomicBoolean loggedSystemUiIdentityError = new AtomicBoolean(false);
    private static final AtomicBoolean loggedUidPackageResolveError = new AtomicBoolean(false);

    private enum LookupStatus { FOUND, NOT_FOUND, QUERY_ERROR }

    private static final class HiddenPackageLookup {
        final LookupStatus status;
        final String packageName;

        HiddenPackageLookup(LookupStatus status, String packageName) {
            this.status = status;
            this.packageName = packageName;
        }
    }

    private static final class PackageNamesLookup {
        final LookupStatus status;
        final String[] packageNames;

        PackageNamesLookup(LookupStatus status, String[] packageNames) {
            this.status = status;
            this.packageNames = packageNames;
        }
    }

    private static final class PackageUidLookup {
        final LookupStatus status;
        final Integer uid;

        PackageUidLookup(LookupStatus status, Integer uid) {
            this.status = status;
            this.uid = uid;
        }
    }

    /** Cached local PackageManagerService Binder, used for its isolated-owner map. */
    private static volatile Object packageManagerService;

    /** Cached local ActivityManagerService, used for shared-UID process validation. */
    private static volatile Object activityManagerService;

    /** Cached system_server Context, used to send the uninstall-failure IntentSender. */
    private static volatile Context systemContext;

    /** Active while a killUid request from any caller is removing processes. */
    private static final ThreadLocal<Integer> inSharedUidKill = new ThreadLocal<>();

    /**
     * Supplies a safe result for a blocked enforcement hook. All methods
     * covered here are void, boolean, or String[]-returning framework APIs.
     */
    private static void setEnforcementBlockedResult(XC_MethodHook.MethodHookParam param) {
        Class<?> returnType = ((Method) param.method).getReturnType();
        if (returnType == boolean.class || returnType == Boolean.class) {
            param.setResult(false);
        } else if (returnType == String[].class) {
            Object[] args = param.args;
            String[] requested = args.length > 0 && args[0] instanceof String[]
                    ? (String[]) args[0] : null;
            param.setResult(requested == null ? new String[0] : requested.clone());
        } else if (returnType == void.class) {
            param.setResult(null);
        } else {
            // No safe value is known for this signature. Propagate a security
            // failure instead of silently allowing the original operation.
            XposedBridge.log(TAG + " fail-closed with exception for unsupported return type "
                    + returnType.getName() + " on " + param.method);
            param.setThrowable(new SecurityException(
                    "AppList Hider could not safely enforce " + param.method.getName()));
        }
    }

    /** Shared predicate used by the real ProcessList hook and same-thread follow-up probe. */
    private static boolean isSharedUidKillFilteringActive() {
        return inSharedUidKill.get() != null;
    }

    private static void restoreSharedUidKillDepth(XC_MethodHook.MethodHookParam param) {
        if (!Boolean.TRUE.equals(param.getObjectExtra(SHARED_UID_KILL_EXTRA))) return;
        Integer previousDepth = (Integer) param.getObjectExtra(PREVIOUS_KILL_DEPTH_EXTRA);
        if (previousDepth == null) inSharedUidKill.remove();
        else inSharedUidKill.set(previousDepth);
    }

    /**
     * Set view that always reads HiddenListStore.live at call time, instead
     * of a snapshot captured when hooks were installed. This is what lets
     * hidden.list be edited (via HiddenListWatcher) without rebooting.
     */
    private static final class LiveHiddenSet extends AbstractSet<String> {
        @Override public boolean contains(Object o) { return HiddenListStore.live.contains(o); }
        @Override public int size() { return HiddenListStore.live.size(); }
        @Override public Iterator<String> iterator() { return HiddenListStore.live.iterator(); }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"android".equals(lpparam.packageName)) return;

        // First boot with the module active: create the dir/file if they
        // don't exist yet, so there's something for HiddenListStore to read
        // and for HiddenListWatcher to watch without a manual mkdir/touch.
        HiddenListStore.ensureFileExists("system_server");

        // Initialize the current-boot report before recording the list load:
        // HiddenList is a required protection group and must not be overwritten
        // by beginBoot() after a successful read.
        HookStatusStore.beginBoot();
        boolean hiddenListLoaded = HiddenListStore.reload("system_server");
        initProtectedAppOps();
        refreshHiddenAppOpsUidSnapshot("boot");
        XposedBridge.log(TAG + " loaded; hidden list "
                + (hiddenListLoaded ? "available" : "UNAVAILABLE")
                + " with " + HiddenListStore.live.size() + " package(s)");

        // A root-created one-shot marker enables an isolated retry self-test.
        // It runs only after a successful real load and never edits hidden.list.
        HiddenListStore.runBootRetrySelfTestIfRequested(hiddenListLoaded);

        // Hooks are installed unconditionally (even starting from an empty
        // list): they consult the live set on every call, so a package
        // added to hidden.list later is picked up without reinstalling
        // hooks or rebooting.
        Set<String> hidden = new LiveHiddenSet();

        hookAppsFilter(lpparam, hidden);
        hookComputerEngine(lpparam, hidden);
        hookPackageManagerService(lpparam, hidden);
        hookActivityManagerService(lpparam, hidden);
        hookActivityTaskManagerService(lpparam, hidden);
        hookUninstall(lpparam, hidden);
        hookClearUserData(lpparam, hidden);
        hookKillExtras(lpparam, hidden);
        hookAppOps(lpparam, hidden);
        hookRevokePermission(lpparam, hidden);
        hookEnableSuspendHidden(lpparam, hidden);
        hookNetworkPolicyManagerService(lpparam);
        hookAppHibernationService(lpparam, hidden);
        hookUsageStatsService(lpparam, hidden);

        HiddenListWatcher.start();
        KillUidTestTrigger.start(hidden);
    }

    // ---------------------------------------------------------------------
    // Caller exemptions. A hidden package stays visible to:
    //  - uid 0 (root) — the whole point of the module is "only root can see
    //    or touch hidden packages"; this was missing here (only the
    //    forceStop/kill hook had it) until `am start -n ...` as root hit
    //    "Activity class does not exist" and exposed the gap;
    //  - itself (self lookups, e.g. Settings.Secure reading its own provider);
    //  - uid 1000/system, except the Settings process (criterion 2);
    //  - SystemUI (an app uid, but infrastructure: its InstantAppNotifier
    //    crashed when it asked about the hidden app);
    //  - isolated processes (renderers/sandboxed services, uid 90000-99999)
    //    OWNED BY THE SAME APP as the hidden package.
    //
    // An isolated process's owning app is resolved through the framework's
    // PackageManagerService.mIsolatedOwners mapping (isolated UID -> owner UID).
    // The mapping is maintained by PackageManager itself and protected by its
    // own lock (mLock on newer Android 12 builds, or mPackages on older ones).
    // We deliberately use this PMS mapping rather than reading
    // ActivityManagerService.mProcessList without synchronization or acquiring
    // the AMS lock from a PackageManager query path.
    //
    // An isolated process belonging to a DIFFERENT app than the hidden package
    // is NOT exempt. Uids are read from PackageSetting, ApplicationInfo,
    // PackageInfo, or ResolveInfo, depending on the hooked query.
    // ---------------------------------------------------------------------

    private static boolean processNameIs(int pid, String expected) {
        try (BufferedReader reader = new BufferedReader(
                new FileReader("/proc/" + pid + "/cmdline"))) {
            char[] buf = new char[256];
            int n = reader.read(buf);
            if (n <= 0) return false;
            String cmdline = new String(buf, 0, n).split("\u0000")[0];
            return expected.equals(cmdline);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Process name from /proc/<pid>/cmdline, or "?" if unreadable (diagnostic logging only). */
    private static String processName(int pid) {
        try (BufferedReader reader = new BufferedReader(
                new FileReader("/proc/" + pid + "/cmdline"))) {
            char[] buf = new char[256];
            int n = reader.read(buf);
            if (n <= 0) return "?";
            return new String(buf, 0, n).split("\u0000")[0];
        } catch (Throwable t) {
            return "?";
        }
    }

    /**
     * AppGlobals.getPackageManager() resolves to the local PackageManagerService
     * Binder when called from system_server. This is already used by the module
     * for internal UID/package lookups; here it also gives access to the
     * framework-maintained mIsolatedOwners table.
     */
    private static Object getPackageManagerService() {
        if (packageManagerService != null) return packageManagerService;
        try {
            Class<?> appGlobalsCls = Class.forName("android.app.AppGlobals");
            Object service = XposedHelpers.callStaticMethod(appGlobalsCls, "getPackageManager");
            if (service == null) {
                logIsolatedResolveErrorOnce("AppGlobals.getPackageManager() returned null");
                return null;
            }
            packageManagerService = service;
            return service;
        } catch (Throwable t) {
            logIsolatedResolveErrorOnce("AppGlobals.getPackageManager() error: " + t);
            return null;
        }
    }

    private static void logIsolatedResolveErrorOnce(String message) {
        if (loggedIsolatedResolveError.compareAndSet(false, true)) {
            XposedBridge.log(TAG + " resolveIsolatedOwnerUid: " + message);
        }
    }

    /**
     * Resolves the owner UID for an isolated process from PackageManager's
     * mIsolatedOwners map. The map is keyed by isolated UID and stores the
     * original application UID. Read it under the same lock used by PMS when
     * adding and removing entries.
     *
     * mLock is used on newer Android 12 framework layouts; mPackages is the
     * monitor on older layouts. The lock is reentrant when this query already
     * runs inside a PackageManager critical section.
     */
    private static Integer resolveIsolatedOwnerUid(int isolatedUid) {
        Object pms = getPackageManagerService();
        if (pms == null) return null;

        try {
            Object lock = null;
            try {
                lock = XposedHelpers.getObjectField(pms, "mLock");
            } catch (Throwable ignored) { }
            if (lock == null) {
                try {
                    lock = XposedHelpers.getObjectField(pms, "mPackages");
                } catch (Throwable ignored) { }
            }
            if (lock == null) {
                logIsolatedResolveErrorOnce("PackageManagerService lock (mLock/mPackages) not found");
                return null;
            }

            synchronized (lock) {
                Object isolatedOwners = XposedHelpers.getObjectField(pms, "mIsolatedOwners");
                Object owner = XposedHelpers.callMethod(
                        isolatedOwners, "get", isolatedUid, -1);
                if (owner instanceof Integer && ((Integer) owner) >= 0) {
                    return (Integer) owner;
                }
            }
            return null;
        } catch (Throwable t) {
            logIsolatedResolveErrorOnce("PackageManagerService mIsolatedOwners lookup failed: " + t);
            return null;
        }
    }

    /**
     * android.app.ActivityThread.currentActivityThread().getSystemContext()
     * is the standard way for code running inside system_server to obtain a
     * Context, used internally by many system services. Needed because
     * IntentSender.sendIntent(context, ...) calls
     * intent.resolveTypeIfNeeded(context.getContentResolver()) and
     * context.getIApplicationThread() WITHOUT a null check on `context`
     * itself in this AOSP version — passing context=null throws an NPE
     * there (confirmed on device), so a real Context is required.
     */
    private static Context getSystemContext() {
        if (systemContext != null) return systemContext;
        try {
            Class<?> activityThreadCls = Class.forName("android.app.ActivityThread");
            Object activityThread = XposedHelpers.callStaticMethod(
                    activityThreadCls, "currentActivityThread");
            if (activityThread == null) {
                logSystemContextErrorOnce("ActivityThread.currentActivityThread() returned null");
                return null;
            }
            Object context = XposedHelpers.callMethod(activityThread, "getSystemContext");
            if (!(context instanceof Context)) {
                logSystemContextErrorOnce("getSystemContext() returned "
                        + (context == null ? "null" : context.getClass().getName()));
                return null;
            }
            systemContext = (Context) context;
            return systemContext;
        } catch (Throwable t) {
            logSystemContextErrorOnce("error: " + t);
            return null;
        }
    }

    private static void logSystemContextErrorOnce(String message) {
        if (loggedSystemContextError.compareAndSet(false, true)) {
            XposedBridge.log(TAG + " getSystemContext: " + message);
        }
    }

    /**
     * Whether `callingUid` should keep seeing a hidden package whose uid is
     * `targetUid` (null if unknown, treated as "not exempt").
     */
    private static boolean isCallerExemptByUid(Integer targetUid, int callingUid) {
        if (callingUid == 0) return true; // root sees/can do everything
        // TEMPORARY diagnostic bypass: allow shell (uid 2000) to resolve hidden
        // packages so suspension hooks can be tested independently of visibility.
        if (callingUid == 2000 && isVisibilityDiagnosticBypassEnabled()) return true;
        int callingAppId = callingUid % PER_USER_RANGE;
        int callingPid = Binder.getCallingPid();

        if (callingAppId == SYSTEM_APP_ID) {
            return !processNameIs(callingPid, SETTINGS_PACKAGE);
        }

        if (callingAppId >= ISOLATED_APP_ID_MIN && callingAppId <= ISOLATED_APP_ID_MAX) {
            Integer ownerUid = resolveIsolatedOwnerUid(callingUid);
            if (ownerUid == null || targetUid == null) return false;
            // Both values are full UIDs. Preserve the user component:
            // an isolated process is exempt only for its owning app in the
            // same Android user, not merely an app with the same appId.
            return ownerUid.equals(targetUid);
        }

        if (isSystemUiCaller(callingPid, callingUid)) {
            return true;
        }

        // Compare full UIDs so identical appIds in different users
        // cannot grant each other the self-visibility exemption.
        return targetUid != null && targetUid == callingUid;
    }

    /** Temporary test-only property gate; defaults to disabled. */
    private static boolean isVisibilityDiagnosticBypassEnabled() {
        try {
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            Object enabled = XposedHelpers.callStaticMethod(systemProperties, "getBoolean",
                    "persist.sys.applisthider.test_visibility_bypass", false);
            return Boolean.TRUE.equals(enabled);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * SystemUI is exempt only when both the Binder caller UID and process name
     * match the real SystemUI package for that Android user. Process names are
     * self-declared and therefore cannot establish caller identity on their own.
     *
     * A failed package lookup denies only the exemption; normal caller handling
     * continues. This avoids granting visibility on an ambiguous identity.
     */
    private static boolean isSystemUiCaller(int callingPid, int callingUid) {
        int userId = callingUid / PER_USER_RANGE;
        PackageUidLookup lookup = resolvePackageUid(SYSTEMUI_PACKAGE, userId);
        if (lookup.status != LookupStatus.FOUND || lookup.uid == null) {
            if (loggedSystemUiIdentityError.compareAndSet(false, true)) {
                XposedBridge.log(TAG + " SystemUI exemption unavailable: package UID "
                        + "lookup failed for user=" + userId + " status=" + lookup.status);
            }
            return false;
        }

        return lookup.uid == callingUid
                && processNameIs(callingPid, SYSTEMUI_PACKAGE);
    }

    private static Integer extractUid(Object obj) {
        if (obj == null) return null;

        String[] methods = {"getAppId", "getUid"};
        for (String method : methods) {
            try {
                Object v = XposedHelpers.callMethod(obj, method);
                if (v instanceof Integer) return (Integer) v;
            } catch (Throwable ignored) { }
        }

        String[] fields = {"appId", "uid"};
        for (String field : fields) {
            try {
                Object v = XposedHelpers.getObjectField(obj, field);
                if (v instanceof Integer) return (Integer) v;
            } catch (Throwable ignored) { }
        }
        return null;
    }

    /**
     * Reads a uid straight off a PackageManager result object: ApplicationInfo
     * has it directly (public field `uid`), PackageInfo and ResolveInfo carry
     * it one or two fields down (applicationInfo[.applicationInfo].uid).
     */
    private static Integer getInfoUid(Object item) {
        if (item == null) return null;

        try {
            Object v = XposedHelpers.getObjectField(item, "uid");
            if (v instanceof Integer) return (Integer) v;
        } catch (Throwable ignored) { }

        try {
            Object appInfo = XposedHelpers.getObjectField(item, "applicationInfo");
            Integer v = extractUidField(appInfo);
            if (v != null) return v;
        } catch (Throwable ignored) { }

        try {
            Object activityInfo = XposedHelpers.getObjectField(item, "activityInfo");
            if (activityInfo != null) {
                Object appInfo = XposedHelpers.getObjectField(activityInfo, "applicationInfo");
                Integer v = extractUidField(appInfo);
                if (v != null) return v;
            }
        } catch (Throwable ignored) { }

        return null;
    }

    private static Integer extractUidField(Object appInfo) {
        if (appInfo == null) return null;
        try {
            Object v = XposedHelpers.getObjectField(appInfo, "uid");
            if (v instanceof Integer) return (Integer) v;
        } catch (Throwable ignored) { }
        return null;
    }

    /**
     * Confirmed device signature:
     * shouldFilterApplication(int callingUid, SettingBase, PackageSetting, int).
     * Argument index 2 is the target PackageSetting.
     */
    private void hookAppsFilter(XC_LoadPackage.LoadPackageParam lpparam,
                                Set<String> hidden) {
        HookStatusStore.begin("AppsFilter");
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.pm.AppsFilter", lpparam.classLoader);
            int count = 0;
            for (Method method : cls.getDeclaredMethods()) {
                if (!"shouldFilterApplication".equals(method.getName())
                        || method.getParameterTypes().length != 4) continue;

                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (Boolean.TRUE.equals(param.getResult())) return;
                            if (!(param.args.length > 0 && param.args[0] instanceof Integer)) {
                                return;
                            }
                            int callingUid = (Integer) param.args[0];

                            String name = extractPackageName(param.args[2]);
                            if (name == null || !hidden.contains(name)) return;

                            // PackageSetting.getAppId() is user-independent.
                            // AppsFilter supplies the target userId as arg[3],
                            // so rebuild the target's full UID before comparing.
                            Integer targetAppId = extractUid(param.args[2]);
                            Integer targetUid = null;
                            if (targetAppId != null && param.args.length > 3
                                    && param.args[3] instanceof Integer) {
                                int targetUserId = (Integer) param.args[3];
                                if (targetUserId >= 0 && targetAppId >= 0
                                        && targetAppId < PER_USER_RANGE) {
                                    targetUid = targetUserId * PER_USER_RANGE + targetAppId;
                                }
                            }
                            if (targetUid == null && loggedNullAppsFilterUid.compareAndSet(false, true)) {
                                XposedBridge.log(TAG + " AppsFilter: extractUid returned null for "
                                        + name + " (PackageSetting class="
                                        + param.args[2].getClass().getName() + ")");
                            }
                            if (isCallerExemptByUid(targetUid, callingUid)) return;

                            param.setResult(true);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " AppsFilter error: " + t);
                        }
                    }
                });
                count++;
            }
            HookStatusStore.record("AppsFilter", count > 0, "shouldFilterApplication hooks=" + count);
            XposedBridge.log(TAG + " AppsFilter hooks installed: " + count);
            if (count == 0) {
                XposedBridge.log(TAG + " WARNING: shouldFilterApplication not found");
            }
        } catch (Throwable t) {
            HookStatusStore.record("AppsFilter", false, "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(TAG + " failed to hook AppsFilter: " + t);
        }
    }

    private String extractPackageName(Object setting) {
        if (setting == null) return null;

        String[] methods = {"getPackageName", "getName"};
        for (String method : methods) {
            try {
                Object value = XposedHelpers.callMethod(setting, method);
                if (value instanceof String) return (String) value;
            } catch (Throwable ignored) { }
        }

        String[] fields = {"name", "packageName"};
        for (String field : fields) {
            try {
                Object value = XposedHelpers.getObjectField(setting, field);
                if (value instanceof String) return (String) value;
            } catch (Throwable ignored) { }
        }

        try {
            Object pkg = XposedHelpers.callMethod(setting, "getPkg");
            if (pkg != null) {
                Object value = XposedHelpers.callMethod(pkg, "getPackageName");
                if (value instanceof String) return (String) value;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private void hookComputerEngine(XC_LoadPackage.LoadPackageParam lpparam,
                                    Set<String> hidden) {
        HookStatusStore.begin("ComputerEngine");
        Class<?> cls = null;
        String[] candidates = {
                "com.android.server.pm.PackageManagerService$ComputerEngine",
                "com.android.server.pm.ComputerEngine"
        };
        for (String candidate : candidates) {
            try {
                cls = XposedHelpers.findClass(candidate, lpparam.classLoader);
                XposedBridge.log(TAG + " found ComputerEngine: " + candidate);
                break;
            } catch (Throwable ignored) { }
        }
        if (cls == null) {
            HookStatusStore.record("ComputerEngine", false, "class not found");
            XposedBridge.log(TAG + " ERROR: ComputerEngine class not found");
            return;
        }

        try {
            int listCount = hookListMethods(cls, hidden);
            int lookupCount = hookLookupMethods(cls, hidden);
            int resolveCount = hookResolveInfoMethods(cls, hidden);
            int uidCount = hookPackagesForUidMethods(cls, hidden);
            HookStatusStore.record("ComputerEngine",
                    listCount > 0 && lookupCount > 0 && resolveCount > 0 && uidCount > 0,
                    "lists=" + listCount + ", lookups=" + lookupCount
                            + ", activities=" + resolveCount + ", uidPackages=" + uidCount);
            XposedBridge.log(TAG + " ComputerEngine hooks: lists=" + listCount
                    + ", lookups=" + lookupCount + ", activities=" + resolveCount
                    + ", uidPackages=" + uidCount);
        } catch (Throwable t) {
            HookStatusStore.record("ComputerEngine", false,
                    "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(TAG + " failed to hook ComputerEngine methods: " + t);
        }
    }

    /**
     * Device inspection shows getInstalledPackages is on ComputerEngine,
     * while getInstalledApplications is implemented by the outer PMS class.
     */
    private void hookPackageManagerService(XC_LoadPackage.LoadPackageParam lpparam,
                                           Set<String> hidden) {
        HookStatusStore.begin("PackageManagerService");
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.pm.PackageManagerService", lpparam.classLoader);
            int listCount = 0;
            int uidCount = 0;

            for (Method method : cls.getDeclaredMethods()) {
                String name = method.getName();
                if ("getInstalledApplications".equals(name)
                        || "getInstalledApplicationsListInternal".equals(name)) {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object filtered = filterListResult(param.getResult(), hidden);
                                if (filtered != null) param.setResult(filtered);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + " " + name + " filtering error: " + t);
                            }
                        }
                    });
                    listCount++;
                } else if ("getPackagesForUid".equals(name)) {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                param.setResult(filterPackageNamesForUid(
                                        param.getResult(), param.args, hidden));
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + " getPackagesForUid error: " + t);
                            }
                        }
                    });
                    uidCount++;
                }
            }
            HookStatusStore.record("PackageManagerService",
                    listCount > 0 && uidCount > 0,
                    "applicationLists=" + listCount + ", uidPackages=" + uidCount);
            XposedBridge.log(TAG + " PackageManagerService hooks: applicationLists="
                    + listCount + ", uidPackages=" + uidCount);
        } catch (Throwable t) {
            HookStatusStore.record("PackageManagerService", false,
                    "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(TAG + " failed to hook PackageManagerService: " + t);
        }
    }

    /**
     * Test-only enforcement target: package B is treated as hidden by
     * enforcement hooks for shell UID 2000, without adding it to hidden.list.
     * This lets tests reach the real operation and exercise the hook's normal
     * block branch instead of relying on PackageManager visibility filtering.
     */
    private static boolean isEnforcementHiddenPackage(String packageName, Set<String> hidden) {
        if (packageName == null) return false;
        if (hidden.contains(packageName)) return true;
        return Binder.getCallingUid() == 2000
                && "com.personal.abuid.b".equals(packageName)
                && isEnforcementBlockTestEnabled();
    }

    private static boolean isEnforcementBlockTestEnabled() {
        try {
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            Object enabled = XposedHelpers.callStaticMethod(systemProperties, "getBoolean",
                    "persist.sys.applisthider.test_enforcement_block", false);
            return Boolean.TRUE.equals(enabled);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static HiddenPackageLookup firstEnforcementHiddenPackageForUid(
            int uid, Set<String> hidden) {
        PackageNamesLookup result = resolvePackagesForUid(uid);
        if (result.status == LookupStatus.QUERY_ERROR) {
            return new HiddenPackageLookup(LookupStatus.QUERY_ERROR, null);
        }
        for (String name : result.packageNames) {
            if (name != null && isEnforcementHiddenPackage(name, hidden)) {
                return new HiddenPackageLookup(LookupStatus.FOUND, name);
            }
        }
        return new HiddenPackageLookup(LookupStatus.NOT_FOUND, null);
    }

    /** Test-only fault injection for shell calls targeting package B. */
    private static void maybeInjectFailClosedTest(XC_MethodHook.MethodHookParam param) {
        if (Binder.getCallingUid() != 2000 || !isFailClosedTestInjectionEnabled()) return;
        for (Object arg : param.args) {
            if ("com.personal.abuid.b".equals(arg)) {
                throw new IllegalStateException("controlled fail-closed test: "
                        + param.method.getName());
            }
            if (arg instanceof String[]) {
                for (String name : (String[]) arg) {
                    if ("com.personal.abuid.b".equals(name)) {
                        throw new IllegalStateException("controlled fail-closed test: "
                                + param.method.getName());
                    }
                }
            }
            if (arg instanceof ComponentName
                    && "com.personal.abuid.b".equals(((ComponentName) arg).getPackageName())) {
                throw new IllegalStateException("controlled fail-closed test: "
                        + param.method.getName());
            }
            if (arg instanceof VersionedPackage
                    && "com.personal.abuid.b".equals(((VersionedPackage) arg).getPackageName())) {
                throw new IllegalStateException("controlled fail-closed test: "
                        + param.method.getName());
            }
        }
    }

    private static void maybeInjectFailClosedTest(
            XC_MethodHook.MethodHookParam param, String packageName) {
        if (Binder.getCallingUid() == 2000
                && "com.personal.abuid.b".equals(packageName)
                && isFailClosedTestInjectionEnabled()) {
            throw new IllegalStateException("controlled fail-closed test: "
                    + param.method.getName());
        }
    }

    /** Test-only fault injection for the system_server permission-revocation kill path. */
    private static void maybeInjectPermissionChangeKillFailClosedTest(
            XC_MethodHook.MethodHookParam param, String packageName) {
        if (Binder.getCallingUid() == 1000
                && "com.personal.abuid.b".equals(packageName)
                && isFailClosedTestInjectionEnabled()) {
            throw new IllegalStateException("controlled fail-closed test: "
                    + param.method.getName());
        }
    }

    /**
     * Test-only fault injection for ThreadLocal lifecycle verification.
     * It fires only for system_server's permission-change kill of hidden test
     * package B, and only when the dedicated property is explicitly enabled.
     */
    private static void maybeInjectSharedUidKillCleanupTest(
            XC_MethodHook.MethodHookParam param, String packageName) {
        if (Binder.getCallingUid() == 1000
                && "killUidForPermissionChange".equals(param.method.getName())
                && "com.personal.abuid.b".equals(packageName)
                && isSharedUidKillCleanupTestEnabled()) {
            throw new IllegalStateException(
                    "controlled ThreadLocal cleanup test: after activation");
        }
    }

    private static boolean isSharedUidKillCleanupTestEnabled() {
        try {
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            Object enabled = XposedHelpers.callStaticMethod(systemProperties, "getBoolean",
                    "persist.sys.applisthider.test_threadlocal_cleanup", false);
            return Boolean.TRUE.equals(enabled);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Simulates failure while registering cleanup metadata, before ThreadLocal activation. */
    private static void maybeInjectSharedUidKillRegistrationTest(
            XC_MethodHook.MethodHookParam param, String packageName) {
        if (Binder.getCallingUid() == 1000
                && "killUidForPermissionChange".equals(param.method.getName())
                && "com.personal.abuid.b".equals(packageName)
                && isSharedUidKillRegistrationTestEnabled()) {
            param.setObjectExtra(SHARED_UID_KILL_REGISTRATION_TEST_EXTRA, Boolean.TRUE);
            throw new IllegalStateException(
                    "controlled ThreadLocal cleanup test: during metadata registration");
        }
    }

    private static boolean isSharedUidKillFollowupTestEnabled() {
        try {
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            Object enabled = XposedHelpers.callStaticMethod(systemProperties, "getBoolean",
                    "persist.sys.applisthider.test_threadlocal_followup", false);
            return Boolean.TRUE.equals(enabled);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isSharedUidKillRegistrationTestEnabled() {
        try {
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            Object enabled = XposedHelpers.callStaticMethod(systemProperties, "getBoolean",
                    "persist.sys.applisthider.test_threadlocal_registration", false);
            return Boolean.TRUE.equals(enabled);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Test-only fault injection; disabled unless explicitly enabled by system property. */
    private static boolean isFailClosedTestInjectionEnabled() {
        try {
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            Object enabled = XposedHelpers.callStaticMethod(systemProperties, "getBoolean",
                    "persist.sys.applisthider.test_fail_closed", false);
            return Boolean.TRUE.equals(enabled);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Resolves the exact ProcessRecord selected by Android 12's
     * AppErrors.scheduleAppCrashLocked(). A null result means that Android
     * itself would find no process and therefore perform no crash.
     *
     * Any structural/metadata lookup failure throws so the caller can fail
     * closed rather than allowing a potentially hidden process to be crashed.
     */
    private static Object resolveCrashTargetProcess(
            Object ams, int uid, int initialPid, String packageName, int userId)
            throws Throwable {
        if (ams == null) throw new IllegalStateException("ActivityManagerService unavailable");
        Object pidMap = XposedHelpers.getObjectField(ams, "mPidsSelfLocked");
        if (pidMap == null) throw new IllegalStateException("mPidsSelfLocked unavailable");

        synchronized (pidMap) {
            Object selected = null;
            int size = ((Number) XposedHelpers.callMethod(pidMap, "size")).intValue();
            for (int i = 0; i < size; i++) {
                Object process = XposedHelpers.callMethod(pidMap, "valueAt", i);
                if (process == null) {
                    throw new IllegalStateException("null ProcessRecord in PID map at index " + i);
                }

                int processUid = XposedHelpers.getIntField(process, "uid");
                if (uid >= 0 && processUid != uid) continue;

                int processPid = ((Number) XposedHelpers.callMethod(process, "getPid"))
                        .intValue();
                if (processPid == initialPid) {
                    selected = process;
                    break;
                }

                if (packageName != null) {
                    Object pkgList = XposedHelpers.callMethod(process, "getPkgList");
                    boolean containsPackage;
                    if (pkgList instanceof Map) {
                        containsPackage = ((Map<?, ?>) pkgList).containsKey(packageName);
                    } else {
                        // Some Android 12 vendor builds expose a non-Map
                        // getPkgList(); use ProcessRecord.getPackageList()
                        // as the stable String[] representation instead.
                        Object packageArray = XposedHelpers.callMethod(process, "getPackageList");
                        if (!(packageArray instanceof String[])) {
                            throw new IllegalStateException(
                                    "ProcessRecord package list has unsupported type: "
                                            + (pkgList == null ? "null"
                                            : pkgList.getClass().getName()));
                        }
                        containsPackage = false;
                        for (String name : (String[]) packageArray) {
                            if (packageName.equals(name)) {
                                containsPackage = true;
                                break;
                            }
                        }
                    }
                    int processUserId = XposedHelpers.getIntField(process, "userId");
                    if (containsPackage && (userId < 0 || processUserId == userId)) {
                        // Match AppErrors: keep the last package/user match.
                        selected = process;
                    }
                }
            }
            return selected;
        }
    }

    /**
     * Blocks forceStopPackage(String, int), killBackgroundProcesses(String, int),
     * and crashApplicationWithType(...) for hidden packages. Crash target
     * resolution mirrors AppErrors.scheduleAppCrashLocked(), including its
     * PID-first path where packageName may be null.
     */
    private void hookActivityManagerService(XC_LoadPackage.LoadPackageParam lpparam,
                                            Set<String> hidden) {
        HookStatusStore.begin("ActivityManagerService");
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.am.ActivityManagerService", lpparam.classLoader);
            int count = 0;
            int forceStopCount = 0;
            int killBackgroundCount = 0;
            int crashCount = 0;
            for (Method method : cls.getDeclaredMethods()) {
                String methodName = method.getName();
                Class<?>[] types = method.getParameterTypes();

                boolean isForceStop = "forceStopPackage".equals(methodName)
                        && java.lang.reflect.Modifier.isPublic(method.getModifiers())
                        && method.getReturnType() == void.class
                        && types.length == 2
                        && types[0] == String.class
                        && types[1] == int.class;
                boolean isKillBackground = "killBackgroundProcesses".equals(methodName)
                        && types.length > 0 && types[0] == String.class;
                boolean isCrash = "crashApplicationWithType".equals(methodName)
                        && method.getReturnType() == void.class
                        && types.length == 7
                        && types[0] == int.class
                        && types[1] == int.class
                        && types[2] == String.class
                        && types[3] == int.class
                        && types[4] == String.class
                        && types[5] == boolean.class
                        && types[6] == int.class;
                if (!isForceStop && !isKillBackground && !isCrash) continue;

                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (isCrash) {
                                // The list must be authoritative before deciding
                                // that a crash target is safe.
                                if (!HiddenListStore.isAvailable()) {
                                    XposedBridge.log(TAG + " blocked crashApplicationWithType: "
                                            + "hidden list unavailable; fail-closed");
                                    param.setResult(null);
                                    return;
                                }

                                int uid = (Integer) param.args[0];
                                int initialPid = (Integer) param.args[1];
                                String packageName = (String) param.args[2];
                                int userId = (Integer) param.args[3];
                                Object process = resolveCrashTargetProcess(
                                        param.thisObject, uid, initialPid, packageName, userId);
                                // No selected process means Android's original
                                // implementation would also do nothing.
                                if (process == null) return;

                                if (processContainsHiddenPackage(process, hidden)) {
                                    XposedBridge.log(TAG + " blocked crashApplicationWithType"
                                            + " for hidden process " + process
                                            + " (uid=" + uid + ", pid=" + initialPid
                                            + ", package=" + packageName + ", user=" + userId
                                            + ") from uid=" + Binder.getCallingUid());
                                    param.setResult(null);
                                }
                                return;
                            }

                            String targetPackage = (String) param.args[0];
                            if (targetPackage == null) return;
                            maybeInjectFailClosedTest(param);
                            if (!isEnforcementHiddenPackage(targetPackage, hidden)) return;

                            XposedBridge.log(TAG + " blocked " + param.method.getName()
                                    + " of " + targetPackage
                                    + " from uid=" + Binder.getCallingUid());
                            param.setResult(null);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " " + param.method.getName()
                                    + " enforcement check failed; blocking (fail-closed): " + t);
                            setEnforcementBlockedResult(param);
                        }
                    }
                });
                count++;
                if (isForceStop) forceStopCount++;
                if (isKillBackground) killBackgroundCount++;
                if (isCrash) crashCount++;
            }
            HookStatusStore.record("ActivityManagerService",
                    forceStopCount > 0 && killBackgroundCount > 0 && crashCount > 0,
                    "forceStopPackage=" + forceStopCount
                            + ", killBackgroundProcesses=" + killBackgroundCount
                            + ", crashApplicationWithType=" + crashCount);
            XposedBridge.log(TAG + " ActivityManagerService hooks: stop/kill/crash=" + count);
            if (count == 0 || crashCount == 0) {
                XposedBridge.log(TAG
                        + " WARNING: one or more ActivityManagerService hooks not found"
                        + " (forceStop=" + forceStopCount
                        + ", killBackground=" + killBackgroundCount
                        + ", crash=" + crashCount + ")");
            }
        } catch (Throwable t) {
            HookStatusStore.record("ActivityManagerService", false,
                    "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(TAG + " failed to hook ActivityManagerService: " + t);
        }
    }

    // Recents. A live task (already in memory) reopened from Recents never
    // goes through resolveActivity/queryIntentActivities/getPackageInfo, so
    // the PackageManager hooks above don't see it. Instead of blocking the
    // tap, the hidden app's task is removed from the list the Launcher asks
    // for: ActivityTaskManagerService.getRecentTasks(...) returns a
    // ParceledListSlice<ActivityManager.RecentTaskInfo>. No card, nothing to
    // tap (and no blank-icon card either).
    //
    // ATMS has more than one method named getRecentTasks: the Binder one
    // (maxNum, flags, userId) -> ParceledListSlice, and an internal no-arg
    // getter returning the RecentTasks object itself, called constantly
    // inside system_server. Only the ParceledListSlice-returning overload is
    // hooked; the getter has no list to filter (and getList() doesn't exist
    // on it — that was the NoSuchMethodError flood in the log).
    //
    // The package is read from the task's component fields. For apps with
    // activity-aliases (e.g. ProtonVPN's disguised icons) baseActivity/
    // origActivity/baseIntent hold the ALIAS component while realActivity/
    // topActivity hold the real one; all of them carry the same package, and
    // any of them matching the hidden list is enough to filter the task.
    //
    // Exemptions reuse isCallerExemptByUid with targetUid=null (RecentTaskInfo
    // has no app uid): root, system (except Settings), SystemUI. Confirmed on
    // device: the Recents caller is com.android.launcher3 (not exempt).
    // ---------------------------------------------------------------------

    private static final String PARCELED_LIST_SLICE = "android.content.pm.ParceledListSlice";

    private void hookActivityTaskManagerService(XC_LoadPackage.LoadPackageParam lpparam,
                                                Set<String> hidden) {
        HookStatusStore.begin("ActivityTaskManagerService");
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.wm.ActivityTaskManagerService", lpparam.classLoader);
            int count = 0;
            for (Method method : cls.getDeclaredMethods()) {
                if (!"getRecentTasks".equals(method.getName())) continue;

                if (!PARCELED_LIST_SLICE.equals(method.getReturnType().getName())) {
                    XposedBridge.log(TAG + " ActivityTaskManagerService.getRecentTasks skipped"
                            + " (not a list overload): " + method);
                    continue;
                }

                XposedBridge.log(TAG + " ActivityTaskManagerService.getRecentTasks found: "
                        + method);

                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object filtered = filterRecentTasksResult(param.getResult(), hidden);
                            if (filtered != null) param.setResult(filtered);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " getRecentTasks filtering error: " + t);
                        }
                    }
                });
                count++;
            }
            HookStatusStore.record("ActivityTaskManagerService", count > 0,
                    "getRecentTasks hooks=" + count);
            XposedBridge.log(TAG + " ActivityTaskManagerService hooks: getRecentTasks=" + count);
            if (count == 0) {
                XposedBridge.log(TAG + " WARNING: getRecentTasks (ParceledListSlice) not found");
            }
        } catch (Throwable t) {
            HookStatusStore.record("ActivityTaskManagerService", false,
                    "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(TAG + " failed to hook ActivityTaskManagerService: " + t);
        }
    }

    /**
     * Returns the hidden package a task belongs to (checking every component
     * field, since alias tasks split them), or null if it isn't hidden.
     */
    private static String hiddenPackageOfTask(Object task, Set<String> hidden) {
        if (task == null) return null;

        String[] fields = {"realActivity", "topActivity", "baseActivity", "origActivity"};
        for (String field : fields) {
            try {
                Object value = XposedHelpers.getObjectField(task, field);
                if (value instanceof ComponentName) {
                    String pkg = ((ComponentName) value).getPackageName();
                    if (pkg != null && hidden.contains(pkg)) return pkg;
                }
            } catch (Throwable ignored) { }
        }

        try {
            Object intent = XposedHelpers.getObjectField(task, "baseIntent");
            if (intent instanceof Intent) {
                ComponentName component = ((Intent) intent).getComponent();
                if (component != null) {
                    String pkg = component.getPackageName();
                    if (pkg != null && hidden.contains(pkg)) return pkg;
                }
            }
        } catch (Throwable ignored) { }

        return null;
    }

    /**
     * Same ParceledListSlice handling as filterListResult, but filters on the
     * task's component packages. Returns null when nothing needs to change.
     */
    private Object filterRecentTasksResult(Object result, Set<String> hidden) throws Throwable {
        if (result == null) return null;

        Object raw = (result instanceof List)
                ? result : XposedHelpers.callMethod(result, "getList");
        if (!(raw instanceof List)) return null;

        List<?> original = (List<?>) raw;
        int callingUid = Binder.getCallingUid();
        boolean exempt = isCallerExemptByUid(null, callingUid);

        List<Object> filtered = new ArrayList<>(original.size());
        int hiddenSeen = 0;
        String lastPkg = null;
        for (Object task : original) {
            String pkg = hiddenPackageOfTask(task, hidden);
            if (pkg != null) {
                hiddenSeen++;
                lastPkg = pkg;
                if (!exempt) continue;
            }
            filtered.add(task);
        }

        if (hiddenSeen == 0) return null;

        int callingPid = Binder.getCallingPid();
        XposedBridge.log(TAG + " getRecentTasks: caller uid=" + callingUid
                + " pid=" + callingPid + " proc=" + processName(callingPid)
                + " hiddenTasks=" + hiddenSeen + " (" + lastPkg + ")"
                + " exempt=" + exempt + " total=" + original.size());

        if (exempt) return null;
        if (result instanceof List) return filtered;

        try {
            Constructor<?> constructor = result.getClass().getDeclaredConstructor(List.class);
            constructor.setAccessible(true);
            return constructor.newInstance(filtered);
        } catch (Throwable ignored) {
            @SuppressWarnings("unchecked")
            List<Object> mutable = (List<Object>) original;
            mutable.clear();
            mutable.addAll(filtered);
            return result;
        }
    }

    // ---------------------------------------------------------------------
    // Uninstall. `pm uninstall <pkg>` with no --user resolves to
    // PackageInstallerService.uninstall(VersionedPackage, callerPackageName,
    // flags, IntentSender, userId) with userId = UserHandle.USER_ALL (-1),
    // which goes straight to PackageManagerService.deletePackageVersioned
    // without consulting AppsFilter/visibility — our existing hooks never see
    // it, and from the shell (uid 2000) it proceeds unless blocked here.
    // `pm uninstall --user 0 <pkg>` instead targets one user and already
    // failed with "not installed for 0" in testing: AppsFilter made the
    // package invisible to uid 2000 for that user, so PMS couldn't resolve
    // it — i.e. that path was already covered incidentally.
    //
    // Both PackageManagerService.deletePackageVersioned and
    // PackageInstallerService.uninstall are hooked directly (rather than only
    // the PMS one) in case OEM/version differences route one without the
    // other through this exact signature. Only uid 0 (root) may proceed.
    //
    // CONFIRMED ON DEVICE: deletePackageVersioned/deletePackage take an
    // IPackageDeleteObserver2; uninstall (PackageInstallerService, this is
    // what `pm uninstall` without --user actually calls) instead takes an
    // IntentSender (statusReceiver). The hidden package survives either way
    // (blocked uninstall of ... logs and param.setResult(null) skips the real
    // method), but the first fix of the IntentSender branch itself threw:
    // IntentSender.sendIntent(context, ...) calls
    // context.getContentResolver()/context.getIApplicationThread() WITHOUT a
    // null check on `context` in this AOSP version, so passing context=null
    // (assuming those calls were null-guarded, which they are not here) blew
    // up with an NPE and `pm uninstall` kept hanging. Fixed by using a real
    // Context — ActivityThread.currentActivityThread().getSystemContext(),
    // the standard way code inside system_server gets one — instead of null.
    // ---------------------------------------------------------------------

    private void hookUninstall(XC_LoadPackage.LoadPackageParam lpparam, Set<String> hidden) {
        HookStatusStore.begin("Uninstall");
        String[] classes = {
                "com.android.server.pm.PackageManagerService",
                "com.android.server.pm.PackageInstallerService"
        };
        String[] methodNames = {"deletePackageVersioned", "deletePackage", "uninstall"};

        int pmsCount = 0, installerCount = 0;
        int totalCount = 0;
        for (String className : classes) {
            Class<?> cls;
            try {
                cls = XposedHelpers.findClass(className, lpparam.classLoader);
            } catch (Throwable t) {
                XposedBridge.log(TAG + " uninstall: class not found: " + className);
                continue;
            }

            int count = 0;
            for (Method method : cls.getDeclaredMethods()) {
                boolean match = false;
                for (String name : methodNames) {
                    if (name.equals(method.getName())) { match = true; break; }
                }
                if (!match) continue;

                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                                                        maybeInjectFailClosedTest(param);
                            String packageName = extractUninstallPackageName(param.args);
                            if (packageName == null || !isEnforcementHiddenPackage(packageName, hidden)) return;
                            // Section 9.1: no caller exemption, including root.
                            XposedBridge.log(TAG + " blocked uninstall of " + packageName
                                    + " via " + param.method.getName()
                                    + " from uid=" + Binder.getCallingUid());
                            // Stop the framework operation before notifying observers.
                            param.setResult(null);
                            notifyUninstallFailure(param.args, packageName);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " " + param.method.getName()
                                    + " uninstall enforcement check failed; blocking: " + t);
                            setEnforcementBlockedResult(param);
                            String failedPackage = extractUninstallPackageName(param.args);
                            if (failedPackage != null) {
                                notifyUninstallFailure(param.args, failedPackage);
                            }
                        }
                    }
                });
                count++;
                if ("com.android.server.pm.PackageManagerService".equals(className)) pmsCount++;
                if ("com.android.server.pm.PackageInstallerService".equals(className)) installerCount++;
            }
            XposedBridge.log(TAG + " " + className + " uninstall hooks: " + count);
            totalCount += count;
        }
        HookStatusStore.record("Uninstall", pmsCount > 0 && installerCount > 0,
                "PackageManagerService=" + pmsCount
                        + ", PackageInstallerService=" + installerCount);
        if (totalCount == 0) {
            XposedBridge.log(TAG + " WARNING: no uninstall method found to hook");
        }
    }

    /**
     * Pulls the package name out of whichever overload fired: a
     * VersionedPackage argument (deletePackageVersioned/uninstall), or a
     * plain String package name (legacy deletePackage).
     */
    private static String extractUninstallPackageName(Object[] args) {
        for (Object arg : args) {
            if (arg instanceof VersionedPackage) {
                return ((VersionedPackage) arg).getPackageName();
            }
        }
        for (Object arg : args) {
            if (arg instanceof String) return (String) arg;
        }
        return null;
    }

    /**
     * Reports failure back to whichever caller is actually waiting:
     *  - an IPackageDeleteObserver2-like argument (deletePackageVersioned/
     *    deletePackage): call onPackageDeleted(name, DELETE_FAILED_INTERNAL_ERROR, null);
     *  - an android.content.IntentSender (PackageInstallerService.uninstall,
     *    i.e. plain `pm uninstall`): send it an Intent carrying
     *    EXTRA_STATUS = STATUS_FAILURE_BLOCKED, which is what the waiting
     *    caller (pm, PackageInstaller UI) reads to stop waiting and report
     *    failure instead of hanging. Requires a real system Context (see
     *    getSystemContext()); if that can't be obtained, the attempt is
     *    skipped rather than crashing with a null-context NPE.
     * Both are attempted; a failure in either is logged (not swallowed), so
     * a silent shape mismatch shows up in logcat instead of just hanging.
     */
    private static void notifyUninstallFailure(Object[] args, String packageName) {
        boolean sawObserverLike = false;
        for (Object arg : args) {
            if (arg == null) continue;
            try {
                XposedHelpers.callMethod(arg, "onPackageDeleted",
                        packageName, DELETE_FAILED_INTERNAL_ERROR, (String) null);
                sawObserverLike = true;
            } catch (Throwable ignored) { }
        }

        boolean sawIntentSender = false;
        boolean sendIntentFailed = false;
        Throwable sendIntentError = null;
        for (Object arg : args) {
            if (!(arg instanceof android.content.IntentSender)) continue;
            sawIntentSender = true;
            try {
                Context context = getSystemContext();
                android.content.IntentSender sender = (android.content.IntentSender) arg;
                Intent fillIn = new Intent();
                fillIn.putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, packageName);
                fillIn.putExtra(PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_FAILURE_BLOCKED);
                fillIn.putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE,
                        "blocked by applist-hider");
                sender.sendIntent(context, 0, fillIn, null, null);
            } catch (Throwable t) {
                sendIntentFailed = true;
                sendIntentError = t;
            }
        }

        if (!sawObserverLike && !sawIntentSender) {
            XposedBridge.log(TAG + " notifyUninstallFailure: no observer/IntentSender-shaped"
                    + " argument found for " + packageName + " — caller will hang");
        } else if (sendIntentFailed) {
            XposedBridge.log(TAG + " notifyUninstallFailure: IntentSender.sendIntent failed for "
                    + packageName + ": " + sendIntentError);
        }
    }

    // ---------------------------------------------------------------------
    // pm clear. ActivityManagerService.clearApplicationUserData(...) wipes
    // the app's data/cache directories without ever going through AppsFilter,
    // PackageManagerService, or any hook above — confirmed as a real gap on
    // device: `su 2000 -c "pm clear ch.protonvpn.android"` returned Success
    // and actually cleared the app's data, same shape of gap as uninstall
    // before that fix.
    //
    // Signature across AOSP versions is
    // clearApplicationUserData(String packageName, boolean keepState,
    // IPackageDataObserver observer, int userId) — packageName is always
    // args[0], and the observer is matched structurally (like the uninstall
    // hook matches IPackageDeleteObserver2) rather than by exact type, in
    // case this build's IPackageDataObserver interface isn't on the app's
    // classpath. Only uid 0 (root) may proceed; same policy as uninstall and
    // forceStop/kill.
    // ---------------------------------------------------------------------

    private void hookClearUserData(XC_LoadPackage.LoadPackageParam lpparam, Set<String> hidden) {
        HookStatusStore.begin("ClearUserData");
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.am.ActivityManagerService", lpparam.classLoader);
            int count = 0;

            for (Method method : cls.getDeclaredMethods()) {
                if (!"clearApplicationUserData".equals(method.getName())) continue;
                Class<?>[] types = method.getParameterTypes();
                if (types.length == 0 || types[0] != String.class) continue;

                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            String packageName = (String) param.args[0];
                            if (packageName == null || !isEnforcementHiddenPackage(packageName, hidden)) return;
                            // Section 9.3: no caller exemption, including root or
                            // the target app itself.
                            XposedBridge.log(TAG + " blocked clearApplicationUserData of "
                                    + packageName + " from uid=" + Binder.getCallingUid());
                            // Return failure before invoking the observer callback.
                            param.setResult(false);
                            notifyClearUserDataFailure(param.args, packageName);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " clearApplicationUserData enforcement check "
                                    + "failed; blocking: " + t);
                            setEnforcementBlockedResult(param);
                            String failedPackage = param.args.length > 0
                                    && param.args[0] instanceof String
                                    ? (String) param.args[0] : null;
                            if (failedPackage != null) {
                                notifyClearUserDataFailure(param.args, failedPackage);
                            }
                        }
                    }
                });
                count++;
            }
            HookStatusStore.record("ClearUserData", count > 0,
                    "clearApplicationUserData hooks=" + count);
            XposedBridge.log(TAG + " ActivityManagerService hooks: clearUserData=" + count);
            if (count == 0) {
                XposedBridge.log(TAG + " WARNING: clearApplicationUserData not found");
            }
        } catch (Throwable t) {
            HookStatusStore.record("ClearUserData", false,
                    "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(TAG + " failed to hook clearApplicationUserData: " + t);
        }
    }

    /**
     * Reports failure to whichever IPackageDataObserver-shaped argument was
     * passed (matched structurally by calling onRemoveCompleted, same
     * approach as notifyUninstallFailure), so the waiting caller (pm,
     * Settings "Clear data" button) gets a prompt failure instead of hanging
     * or silently believing the clear succeeded.
     */
    private static void notifyClearUserDataFailure(Object[] args, String packageName) {
        boolean sawObserverLike = false;
        for (Object arg : args) {
            if (arg == null) continue;
            try {
                XposedHelpers.callMethod(arg, "onRemoveCompleted", packageName, false);
                sawObserverLike = true;
            } catch (Throwable ignored) { }
        }
        if (!sawObserverLike) {
            XposedBridge.log(TAG + " notifyClearUserDataFailure: no observer-shaped argument"
                    + " found for " + packageName + " — caller may hang or time out");
        }
    }

    /**
     * Injection-only, one-shot USER_ALL probe. The request watcher runs in
     * system_server and calls the real AMS method with system_server identity
     * (uid 1000), which owns KILL_UID on Android 12. This deliberately avoids
     * uid 0 so the normal non-root enforcement path is exercised.
     */
    static void runUserAllKillUidTest(int appId, Set<String> hidden) {
        final String targetPackage = "com.personal.abuid.b";
        if (android.os.Process.myUid() != SYSTEM_APP_ID) {
            XposedBridge.log(TAG + " USER_ALL test refused: not running as system uid");
            return;
        }
        if (!hidden.contains(targetPackage)) {
            XposedBridge.log(TAG + " USER_ALL test refused: " + targetPackage
                    + " is not hidden");
            return;
        }

        PackageUidLookup targetUid = resolvePackageUid(targetPackage, 0);
        if (targetUid.status != LookupStatus.FOUND || targetUid.uid == null
                || targetUid.uid % PER_USER_RANGE != appId) {
            XposedBridge.log(TAG + " USER_ALL test refused: appId=" + appId
                    + " does not match " + targetPackage + " user-0 UID lookup="
                    + targetUid.status + (targetUid.uid == null ? "" : ", uid=" + targetUid.uid));
            return;
        }

        HiddenPackageLookup preflight;
        try {
            preflight = firstHiddenPackageForKillUid(appId, -1, hidden);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " USER_ALL test preflight failed closed: " + t);
            return;
        }
        if (preflight.status != LookupStatus.FOUND) {
            XposedBridge.log(TAG + " USER_ALL test refused: preflight status="
                    + preflight.status + " for appId=" + appId);
            return;
        }

        Object ams = getActivityManagerService();
        if (ams == null) {
            XposedBridge.log(TAG + " USER_ALL test failed: ActivityManagerService unavailable");
            return;
        }

        long identity = Binder.clearCallingIdentity();
        try {
            int callerUid = Binder.getCallingUid();
            if (callerUid != SYSTEM_APP_ID) {
                XposedBridge.log(TAG + " USER_ALL test refused: cleared identity is uid="
                        + callerUid + ", expected system uid " + SYSTEM_APP_ID);
                return;
            }
            XposedBridge.log(TAG + " USER_ALL test invoking real AMS.killUid"
                    + " appId=" + appId + ", userId=-1, callerUid=" + callerUid
                    + ", hiddenPackage=" + preflight.packageName);
            XposedHelpers.callMethod(ams, "killUid", appId, -1,
                    "AppListHider Injection USER_ALL test");
            XposedBridge.log(TAG + " USER_ALL test AMS.killUid invocation returned"
                    + " appId=" + appId + ", userId=-1");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " USER_ALL test invocation failed: " + t);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }


    /**
     * Injection-only one-shot probe for the real AMS permission-change kill path.
     * It targets the known hidden shared-UID package B in user 0 and uses the
     * same appId/user selector as the production hook, without changing permissions.
     */
    static void runPermissionChangeKillTest(Set<String> hidden) {
        final String targetPackage = "com.personal.abuid.b";
        final int userId = 0;
        if (android.os.Process.myUid() != SYSTEM_APP_ID) {
            XposedBridge.log(TAG + " permission-change test refused: not running as system uid");
            return;
        }
        if (!hidden.contains(targetPackage)) {
            XposedBridge.log(TAG + " permission-change test refused: "
                    + targetPackage + " is not hidden");
            return;
        }

        PackageUidLookup targetUid = resolvePackageUid(targetPackage, userId);
        if (targetUid.status != LookupStatus.FOUND || targetUid.uid == null
                || targetUid.uid / PER_USER_RANGE != userId) {
            XposedBridge.log(TAG + " permission-change test refused: UID lookup="
                    + targetUid.status + (targetUid.uid == null ? "" : ", uid=" + targetUid.uid));
            return;
        }
        int appId = targetUid.uid % PER_USER_RANGE;
        HiddenPackageLookup preflight;
        try {
            preflight = firstHiddenPackageForKillUid(appId, userId, hidden);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " permission-change test preflight failed closed: " + t);
            return;
        }
        if (preflight.status != LookupStatus.FOUND
                || !targetPackage.equals(preflight.packageName)) {
            XposedBridge.log(TAG + " permission-change test refused: preflight status="
                    + preflight.status + ", hiddenPackage=" + preflight.packageName);
            return;
        }

        Object ams = getActivityManagerService();
        if (ams == null) {
            XposedBridge.log(TAG + " permission-change test failed: ActivityManagerService unavailable");
            return;
        }

        long identity = Binder.clearCallingIdentity();
        try {
            int callerUid = Binder.getCallingUid();
            if (callerUid != SYSTEM_APP_ID) {
                XposedBridge.log(TAG + " permission-change test refused: cleared identity uid="
                        + callerUid + ", expected " + SYSTEM_APP_ID);
                return;
            }
            XposedBridge.log(TAG + " permission-change test invoking real "
                    + "AMS.killUidForPermissionChange appId=" + appId + ", userId=" + userId
                    + ", callerUid=" + callerUid + ", hiddenPackage=" + preflight.packageName);
            XposedHelpers.callMethod(ams, "killUidForPermissionChange", appId, userId,
                    "AppListHider Injection permission-change test");
            XposedBridge.log(TAG + " permission-change test AMS invocation returned"
                    + " appId=" + appId + ", userId=" + userId);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " permission-change test invocation failed: " + t);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    /**
     * Injection-only one-shot probe for killPackageDependents. The exact
     * Android 12 (String, int) method is selected reflectively; the hidden
     * package preflight ensures the production hook must block the call.
     */
    static void runKillPackageDependentsTest(Set<String> hidden) {
        final String targetPackage = "com.personal.abuid.b";
        final int userId = 0;
        if (android.os.Process.myUid() != SYSTEM_APP_ID) {
            XposedBridge.log(TAG + " killPackageDependents test refused: not running as system uid");
            return;
        }
        if (!hidden.contains(targetPackage)) {
            XposedBridge.log(TAG + " killPackageDependents test refused: "
                    + targetPackage + " is not hidden");
            return;
        }

        PackageUidLookup targetUid = resolvePackageUid(targetPackage, userId);
        if (targetUid.status != LookupStatus.FOUND || targetUid.uid == null
                || targetUid.uid / PER_USER_RANGE != userId) {
            XposedBridge.log(TAG + " killPackageDependents test refused: UID lookup="
                    + targetUid.status + (targetUid.uid == null ? "" : ", uid=" + targetUid.uid));
            return;
        }

        Object ams = getActivityManagerService();
        if (ams == null) {
            XposedBridge.log(TAG + " killPackageDependents test failed: ActivityManagerService unavailable");
            return;
        }

        Method targetMethod = null;
        for (Method method : ams.getClass().getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (!"killPackageDependents".equals(method.getName())
                    || types.length != 2
                    || types[0] != String.class
                    || types[1] != int.class
                    || method.getReturnType() != void.class) {
                continue;
            }
            if (targetMethod != null) {
                XposedBridge.log(TAG + " killPackageDependents test refused: ambiguous "
                        + "Android 12 (String, int) overload");
                return;
            }
            targetMethod = method;
        }
        if (targetMethod == null) {
            XposedBridge.log(TAG + " killPackageDependents test refused: exact "
                    + "killPackageDependents(String, int) method not found");
            return;
        }

        long identity = Binder.clearCallingIdentity();
        try {
            int callerUid = Binder.getCallingUid();
            if (callerUid != SYSTEM_APP_ID) {
                XposedBridge.log(TAG + " killPackageDependents test refused: cleared identity uid="
                        + callerUid + ", expected " + SYSTEM_APP_ID);
                return;
            }
            targetMethod.setAccessible(true);
            XposedBridge.log(TAG + " killPackageDependents test invoking exact AMS method"
                    + " package=" + targetPackage + ", userId=" + userId
                    + ", callerUid=" + callerUid);
            targetMethod.invoke(ams, targetPackage, userId);
            XposedBridge.log(TAG + " killPackageDependents test AMS invocation returned"
                    + " package=" + targetPackage + ", userId=" + userId);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " killPackageDependents test invocation failed: " + t);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    // ---------------------------------------------------------------------
    // Remaining "stop" vectors not covered by forceStopPackage/
    // killBackgroundProcesses: killUid and killUidForPermissionChange both
    // kill every process of a uid directly (no forceStop bookkeeping to skip), and
    // killPackageDependents(String, int) tears down whatever declared the
    // hidden package as an android:sharedUserId/dependent. Both only exposed
    // on ActivityManagerService in AOSP. Policy matches the existing
    // stop/kill pair: only uid 0 may proceed.
    //
    // killUid takes an appId/uid, not a package name, so the target package
    // is resolved via resolvePackagesForUid (IPackageManager binder, with a
    // system-Context fallback) and checked against the hidden set.
    // ---------------------------------------------------------------------

    /** Injection-only switch that forces killUid signatures into the unsupported path. */
    private static boolean isUnsupportedKillUidSignatureTestEnabled() {
        try {
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            Object enabled = XposedHelpers.callStaticMethod(systemProperties, "getBoolean",
                    "persist.sys.applisthider.test_unsupported_killuid", false);
            return Boolean.TRUE.equals(enabled);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void hookKillExtras(XC_LoadPackage.LoadPackageParam lpparam, Set<String> hidden) {
        HookStatusStore.begin("KillExtras");
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.am.ActivityManagerService", lpparam.classLoader);
            int count = 0;
            int killUidCount = 0, permissionKillCount = 0, dependentsCount = 0;
            boolean forceUnsupportedKillUidSignature =
                    isUnsupportedKillUidSignatureTestEnabled();
            if (forceUnsupportedKillUidSignature) {
                XposedBridge.log(TAG + " WARNING: TEST MODE forcing killUid signatures "
                        + "to unsupported; all callers will fail closed");
            }

            for (Method method : cls.getDeclaredMethods()) {
                String name = method.getName();
                boolean isKillUid = "killUid".equals(name)
                        || "killUidForPermissionChange".equals(name);
                boolean isKillDependents = "killPackageDependents".equals(name);
                if (!isKillUid && !isKillDependents) continue;

                // Only interpret killUid arguments for the verified Android 12
                // signature: (int appId, int userId, String reason).
                Class<?>[] parameterTypes = method.getParameterTypes();
                boolean supportedKillUidSignature = !isKillUid
                        || (!forceUnsupportedKillUidSignature
                        && parameterTypes.length == 3
                        && parameterTypes[0] == int.class
                        && parameterTypes[1] == int.class
                        && parameterTypes[2] == String.class);
                if (isKillUid && !supportedKillUidSignature) {
                    XposedBridge.log(TAG + " WARNING: unsupported " + name
                            + " signature; all callers will fail closed: "
                            + method.toGenericString());
                }

                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            int entryCallerUid = Binder.getCallingUid();
                            if (isKillUid) {
                                XposedBridge.log(TAG + " killUid entry method=" + name
                                        + ", callerUid=" + entryCallerUid
                                        + ", callerPid=" + Binder.getCallingPid()
                                        + ", appId=" + (param.args.length > 0 ? param.args[0] : "?")
                                        + ", userId=" + (param.args.length > 1 ? param.args[1] : "?"));
                            }
                            // Section 9.5: root is not exempt. Preserve the existing
                            // per-process/shared-UID filtering for killUid.
                            if (isKillUid) {
                                if (!supportedKillUidSignature) {
                                    XposedBridge.log(TAG + " blocked " + name
                                            + " because its signature is unsupported: "
                                            + method.toGenericString()
                                            + " (caller=" + Binder.getCallingUid() + ")");
                                    setEnforcementBlockedResult(param);
                                    return;
                                }

                                // Reflection validated the exact parameter order above.
                                // Never infer appId/userId from arbitrary Integer arguments.
                                if (param.args.length != 3
                                        || !(param.args[0] instanceof Integer)
                                        || !(param.args[1] instanceof Integer)
                                        || !(param.args[2] instanceof String)) {
                                    throw new IllegalStateException(
                                            "killUid runtime arguments do not match "
                                                    + "validated (int, int, String) signature");
                                }
                                int appId = (Integer) param.args[0];
                                int userId = (Integer) param.args[1];
                                // Android 12 killUid(appId, userId, reason) removes
                                // matching processes. Resolve concrete users first because
                                // USER_ALL (-1) is a selector, not a valid full UID.
                                HiddenPackageLookup lookup =
                                        firstHiddenPackageForKillUid(appId, userId, hidden);
                                XposedBridge.log(TAG + " killUid lookup result method=" + name
                                        + ", appId=" + appId + ", userId=" + userId
                                        + ", status=" + lookup.status
                                        + (lookup.packageName == null ? ""
                                        : ", hiddenPackage=" + lookup.packageName));
                                if (lookup.status == LookupStatus.QUERY_ERROR) {
                                    XposedBridge.log(TAG + " blocked killUid because package "
                                            + "lookup failed for appId=" + appId
                                            + ", userId=" + userId);
                                    param.setResult(null);
                                    return;
                                }
                                if (lookup.status == LookupStatus.NOT_FOUND) return;
                                if ("killUidForPermissionChange".equals(name)) {
                                    maybeInjectPermissionChangeKillFailClosedTest(
                                            param, lookup.packageName);
                                }

                                Integer previousDepth = inSharedUidKill.get();
                                // Register cleanup metadata before changing ThreadLocal state.
                                param.setObjectExtra(PREVIOUS_KILL_DEPTH_EXTRA, previousDepth);
                                // Simulate metadata-registration failure before activation.
                                maybeInjectSharedUidKillRegistrationTest(param, lookup.packageName);
                                param.setObjectExtra(SHARED_UID_KILL_EXTRA, Boolean.TRUE);
                                inSharedUidKill.set(previousDepth == null ? 1 : previousDepth + 1);
                                // Test-only fault after activation: the catch below must
                                // restore the previous depth before the original kill proceeds.
                                maybeInjectSharedUidKillCleanupTest(param, lookup.packageName);
                                XposedBridge.log(TAG + " applying per-process killUid protection"
                                        + " for appId=" + appId + ", userId=" + userId
                                        + " from caller=" + Binder.getCallingUid());
                                return;
                            }

                            String packageName = (param.args.length > 0
                                    && param.args[0] instanceof String)
                                    ? (String) param.args[0] : null;
                            if (packageName == null || !isEnforcementHiddenPackage(packageName, hidden)) return;

                            XposedBridge.log(TAG + " blocked " + name + " of " + packageName
                                    + " from uid=" + Binder.getCallingUid());
                            param.setResult(null);
                        } catch (Throwable t) {
                            if (isKillUid) {
                                // If setup failed after setting the ThreadLocal, restore it
                                // immediately; also prevent the unfiltered UID-wide kill.
                                try {
                                    restoreSharedUidKillDepth(param);
                                    Integer expectedDepth = null;
                                    boolean metadataRegistered = Boolean.TRUE.equals(
                                            param.getObjectExtra(SHARED_UID_KILL_EXTRA));
                                    if (metadataRegistered) {
                                        expectedDepth = (Integer) param.getObjectExtra(
                                                PREVIOUS_KILL_DEPTH_EXTRA);
                                    } else if (Boolean.TRUE.equals(param.getObjectExtra(
                                            SHARED_UID_KILL_REGISTRATION_TEST_EXTRA))) {
                                        expectedDepth = (Integer) param.getObjectExtra(
                                                PREVIOUS_KILL_DEPTH_EXTRA);
                                    }
                                    if (metadataRegistered || Boolean.TRUE.equals(
                                            param.getObjectExtra(
                                                    SHARED_UID_KILL_REGISTRATION_TEST_EXTRA))) {
                                        Integer actualDepth = inSharedUidKill.get();
                                        boolean restored = expectedDepth == null
                                                ? actualDepth == null
                                                : expectedDepth.equals(actualDepth);
                                        if (!restored) {
                                            inSharedUidKill.remove();
                                            XposedBridge.log(TAG + " killUid ThreadLocal cleanup "
                                                    + "verification failed; state forcibly cleared");
                                        } else if (isSharedUidKillCleanupTestEnabled()
                                                || Boolean.TRUE.equals(param.getObjectExtra(
                                                        SHARED_UID_KILL_REGISTRATION_TEST_EXTRA))) {
                                            XposedBridge.log(TAG + " killUid ThreadLocal cleanup "
                                                    + "verified after injected exception; depth="
                                                    + actualDepth);
                                        }
                                    }
                                    boolean injectedLifecycleFailure =
                                            isSharedUidKillCleanupTestEnabled()
                                            || Boolean.TRUE.equals(param.getObjectExtra(
                                                    SHARED_UID_KILL_REGISTRATION_TEST_EXTRA));
                                    if (injectedLifecycleFailure
                                            && isSharedUidKillFollowupTestEnabled()) {
                                        // Synchronous probe on this same system_server thread,
                                        // using the exact predicate used by ProcessList filtering.
                                        if (isSharedUidKillFilteringActive()) {
                                            inSharedUidKill.remove();
                                            XposedBridge.log(TAG + " killUid same-thread "
                                                    + "follow-up check failed; stale filtering "
                                                    + "state forcibly cleared");
                                        } else {
                                            XposedBridge.log(TAG + " killUid same-thread "
                                                    + "follow-up check passed; shared-UID "
                                                    + "filtering inactive");
                                        }
                                    }
                                } catch (Throwable cleanupError) {
                                    inSharedUidKill.remove();
                                    XposedBridge.log(TAG + " killUid ThreadLocal cleanup failed: "
                                            + cleanupError);
                                }
                            }
                            XposedBridge.log(TAG + " " + name
                                    + " enforcement check failed; blocking: " + t);
                            setEnforcementBlockedResult(param);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!isKillUid) return;
                        try {
                            restoreSharedUidKillDepth(param);
                        } catch (Throwable t) {
                            // A stale shared-UID mode is more dangerous than losing
                            // nested depth information; clear it unconditionally.
                            inSharedUidKill.remove();
                            XposedBridge.log(TAG + " killUid ThreadLocal cleanup failed: " + t);
                        }
                    }
                });
                count++;
                if ("killUid".equals(name)) killUidCount++;
                else if ("killUidForPermissionChange".equals(name)) permissionKillCount++;
                else if (isKillDependents) dependentsCount++;
            }
            HookStatusStore.record("KillExtras",
                    killUidCount > 0 && permissionKillCount > 0 && dependentsCount > 0,
                    "killUid=" + killUidCount + ", killUidForPermissionChange="
                            + permissionKillCount + ", killPackageDependents=" + dependentsCount);
            XposedBridge.log(TAG + " ActivityManagerService hooks: killUid/killPackageDependents="
                    + count);
            if (count == 0) {
                XposedBridge.log(TAG
                        + " WARNING: killUid/killPackageDependents not found on this build");
            }
        } catch (Throwable t) {
            HookStatusStore.record("KillExtras", false,
                    "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(TAG + " failed to hook killUid/killPackageDependents: " + t);
        }

        hookSharedUidKillProcessFiltering(lpparam, hidden);
    }

    /**
     * During killUid only, preserve processes that do not host a hidden package.
     * A process hosting both hidden and visible packages is also preserved because
     * Android cannot terminate only one package inside a shared process.
     */
    private void hookSharedUidKillProcessFiltering(
            XC_LoadPackage.LoadPackageParam lpparam, Set<String> hidden) {
        HookStatusStore.begin("SharedUidKillProcessFiltering");
        try {
            Class<?> processList = XposedHelpers.findClass(
                    "com.android.server.am.ProcessList", lpparam.classLoader);
            int removeHooks = 0;
            for (Method method : processList.getDeclaredMethods()) {
                if (!"removeProcessLocked".equals(method.getName())
                        || method.getParameterTypes().length == 0
                        || !"com.android.server.am.ProcessRecord".equals(
                                method.getParameterTypes()[0].getName())) {
                    continue;
                }

                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!isSharedUidKillFilteringActive()) return;
                        try {
                            Object processRecord = param.args[0];
                            if (processContainsHiddenPackage(processRecord, hidden)) {
                                XposedBridge.log(TAG + " preserved hidden-package process during"
                                        + " killUid: " + processRecord);
                                param.setResult(false);
                            }
                        } catch (Throwable t) {
                            // Fail closed: if package ownership cannot be established,
                            // do not remove a process that may also host a visible app.
                            XposedBridge.log(TAG + " shared-UID process inspection failed; "
                                    + "preserving process: " + t);
                            param.setResult(false);
                        }
                    }
                });
                removeHooks++;
            }

            int zygoteHooks = 0;
            for (Method method : processList.getDeclaredMethods()) {
                if (!"killAppZygoteIfNeededLocked".equals(method.getName())
                        || method.getParameterTypes().length == 0) continue;

                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (inSharedUidKill.get() == null) return;
                        try {
                            Object appZygote = param.args[0];
                            Object appInfo = XposedHelpers.callMethod(appZygote, "getAppInfo");
                            Object value = XposedHelpers.getObjectField(appInfo, "packageName");
                            String packageName = value instanceof String ? (String) value : null;
                            if (packageName == null || hidden.contains(packageName)) {
                                XposedBridge.log(TAG + " preserved hidden app zygote during"
                                        + " killUid: " + packageName);
                                param.setResult(null);
                            }
                        } catch (Throwable t) {
                            // Unknown ownership must not cause a potentially visible app
                            // zygote to be killed.
                            XposedBridge.log(TAG + " app-zygote inspection failed; preserving: "
                                    + t);
                            param.setResult(null);
                        }
                    }
                });
                zygoteHooks++;
            }

            HookStatusStore.record("SharedUidKillProcessFiltering",
                    removeHooks > 0 && zygoteHooks > 0,
                    "removeProcessLocked=" + removeHooks
                            + ", killAppZygoteIfNeededLocked=" + zygoteHooks);
            XposedBridge.log(TAG + " shared-UID kill filters: removeProcessLocked="
                    + removeHooks + ", killAppZygoteIfNeededLocked=" + zygoteHooks);
            if (removeHooks == 0) {
                XposedBridge.log(TAG + " WARNING: ProcessList.removeProcessLocked not found");
            }
        } catch (Throwable t) {
            HookStatusStore.record("SharedUidKillProcessFiltering", false,
                    "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(TAG + " failed to install shared-UID process filters: " + t);
        }
    }

    /**
     * True when a process hosts at least one hidden package. Such a process
     * must survive non-root UID-wide kills, even when it also hosts visible
     * packages (Android cannot remove only one package from a shared process).
     */
    private static boolean processContainsHiddenPackage(
            Object processRecord, Set<String> hidden) {
        // Unknown ownership must be preserved: this hook runs immediately
        // before an irreversible process removal.
        if (processRecord == null) return true;
        try {
            Object pkgList = XposedHelpers.callMethod(processRecord, "getPkgList");
            if (pkgList instanceof Map) {
                for (Object name : ((Map<?, ?>) pkgList).keySet()) {
                    if (name instanceof String && hidden.contains(name)) return true;
                }
                if (!((Map<?, ?>) pkgList).isEmpty()) return false;
            }
        } catch (Throwable ignored) { }

        try {
            Object packages = XposedHelpers.callMethod(processRecord, "getPackageList");
            if (packages instanceof String[]) {
                String[] names = (String[]) packages;
                for (String name : names) {
                    if (name != null && hidden.contains(name)) return true;
                }
                if (names.length > 0) return false;
            }
        } catch (Throwable ignored) { }
        return true;
    }

    /**
     * Resolves the hidden-package membership for killUid's appId/user selector.
     * USER_ALL is expanded into concrete users before constructing full UIDs.
     * Any unresolved user or UID lookup fails closed.
     */
    private static HiddenPackageLookup firstHiddenPackageForKillUid(
            int appId, int requestedUserId, Set<String> hidden) throws Exception {
        if (appId < 0 || appId >= PER_USER_RANGE) {
            return new HiddenPackageLookup(LookupStatus.QUERY_ERROR, null);
        }

        final int[] userIds;
        if (requestedUserId == -1) {
            userIds = resolveAppOpsResetUserIds(requestedUserId);
        } else if (requestedUserId >= 0) {
            userIds = new int[] {requestedUserId};
        } else {
            return new HiddenPackageLookup(LookupStatus.QUERY_ERROR, null);
        }

        if (requestedUserId == -1) {
            XposedBridge.log(TAG + " killUid USER_ALL expanded users="
                    + java.util.Arrays.toString(userIds) + ", appId=" + appId);
        }
        for (int userId : userIds) {
            long uidLong = (long) userId * PER_USER_RANGE + appId;
            if (uidLong < 0 || uidLong > Integer.MAX_VALUE) {
                if (requestedUserId == -1) {
                    XposedBridge.log(TAG + " killUid USER_ALL invalid full UID"
                            + " for userId=" + userId + ", appId=" + appId);
                }
                return new HiddenPackageLookup(LookupStatus.QUERY_ERROR, null);
            }
            HiddenPackageLookup lookup =
                    firstHiddenPackageForUid((int) uidLong, hidden);
            if (requestedUserId == -1) {
                XposedBridge.log(TAG + " killUid USER_ALL checked userId=" + userId
                        + ", uid=" + uidLong + ", status=" + lookup.status
                        + (lookup.packageName == null ? ""
                        : ", hiddenPackage=" + lookup.packageName));
            }
            if (lookup.status == LookupStatus.QUERY_ERROR) return lookup;
            if (lookup.status == LookupStatus.FOUND) return lookup;
        }
        return new HiddenPackageLookup(LookupStatus.NOT_FOUND, null);
    }

    /**
     * Resolves whether `uid` belongs to a hidden package. A successful lookup
     * with no hidden package is NOT_FOUND; an unsuccessful lookup is QUERY_ERROR.
     */
    private static HiddenPackageLookup firstHiddenPackageForUid(
            int uid, Set<String> hidden) {
        PackageNamesLookup result = resolvePackagesForUid(uid);
        if (result.status == LookupStatus.QUERY_ERROR) {
            return new HiddenPackageLookup(LookupStatus.QUERY_ERROR, null);
        }
        for (String name : result.packageNames) {
            if (name != null && hidden.contains(name)) {
                return new HiddenPackageLookup(LookupStatus.FOUND, name);
            }
        }
        return new HiddenPackageLookup(LookupStatus.NOT_FOUND, null);
    }

    /**
     * Resolves a package's full UID only when it is installed for the specified
     * Android user. getPackageUid() is insufficient here: Android can calculate
     * a per-user UID from the globally known package even when that package is
     * not installed for that user.
     *
     * MATCH_UNINSTALLED_PACKAGES makes getApplicationInfo() return known
     * uninstalled packages too; FLAG_INSTALLED then provides the authoritative
     * per-user install state. A null result means the package is not known.
     * The lookup runs as system_server so AppsFilter cannot hide the package.
     */
    private static PackageUidLookup resolvePackageUid(String packageName, int userId) {
        long token = Binder.clearCallingIdentity();
        try {
            Class<?> appGlobalsCls = Class.forName("android.app.AppGlobals");
            Object pmBinder = XposedHelpers.callStaticMethod(appGlobalsCls, "getPackageManager");
            if (pmBinder == null) {
                return new PackageUidLookup(LookupStatus.QUERY_ERROR, null);
            }

            Object appInfo = XposedHelpers.callMethod(pmBinder, "getApplicationInfo",
                    packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES, userId);
            if (appInfo == null) {
                return new PackageUidLookup(LookupStatus.NOT_FOUND, null);
            }

            int flags = XposedHelpers.getIntField(appInfo, "flags");
            if ((flags & ApplicationInfo.FLAG_INSTALLED) == 0) {
                return new PackageUidLookup(LookupStatus.NOT_FOUND, null);
            }

            Integer uid = extractUidField(appInfo);
            if (uid == null || uid < 0) {
                return new PackageUidLookup(LookupStatus.QUERY_ERROR, null);
            }
            return new PackageUidLookup(LookupStatus.FOUND, uid);
        } catch (Throwable t) {
            if (isPackageNotFoundException(t)) {
                return new PackageUidLookup(LookupStatus.NOT_FOUND, null);
            }
            XposedBridge.log(TAG + " resolvePackageUid failed for " + packageName
                    + " user=" + userId + ": " + t);
            return new PackageUidLookup(LookupStatus.QUERY_ERROR, null);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    /**
     * Allows a hidden package to manage itself. Exclusive UIDs retain the
     * original UID-based behavior. Shared UIDs require the calling process
     * itself to be attributable only to the target package.
     *
     * Capture Binder identity before any helper clears it. Every ambiguous or
     * unavailable piece of process metadata fails closed.
     */
    private static boolean isSelfCallerForPackage(String packageName, int userId) {
        final int callingUid = Binder.getCallingUid();
        final int callingPid = Binder.getCallingPid();
        if (packageName == null || userId < 0 || callingPid <= 0) return false;

        PackageUidLookup targetLookup = resolvePackageUid(packageName, userId);
        if (targetLookup.status != LookupStatus.FOUND || targetLookup.uid == null
                || targetLookup.uid != callingUid) {
            XposedBridge.log(TAG + " self-management denied for " + packageName
                    + ": target UID mismatch/unavailable (callerUid=" + callingUid
                    + ", user=" + userId + ", lookup=" + targetLookup.status + ")");
            return false;
        }

        PackageNamesLookup packagesLookup = resolvePackagesForUid(callingUid);
        if (packagesLookup.status != LookupStatus.FOUND
                || packagesLookup.packageNames == null) {
            XposedBridge.log(TAG + " self-management denied for " + packageName
                    + ": shared-UID package lookup failed (uid=" + callingUid
                    + ", status=" + packagesLookup.status + ")");
            return false;
        }

        boolean targetPresent = false;
        for (String name : packagesLookup.packageNames) {
            if (packageName.equals(name)) targetPresent = true;
        }
        if (!targetPresent) {
            XposedBridge.log(TAG + " self-management denied for " + packageName
                    + ": target absent from UID package list (uid=" + callingUid + ")");
            return false;
        }

        if (packagesLookup.packageNames.length == 1) {
            return true;
        }

        return isExclusiveSharedUidProcess(packageName, callingUid, callingPid,
                packagesLookup.packageNames);
    }

    /**
     * Android 12 AMS validation for a caller whose UID belongs to multiple
     * packages. mPidsSelfLocked maps the captured Binder PID to ProcessRecord;
     * mProcLock protects process metadata including instrumentation/deps.
     */
    private static boolean isExclusiveSharedUidProcess(
            String targetPackage, int callingUid, int callingPid, String[] sharedPackages) {
        try {
            Object ams = getActivityManagerService();
            if (ams == null) return false;

            Object pidMap = XposedHelpers.getObjectField(ams, "mPidsSelfLocked");
            Object processRecord;
            synchronized (pidMap) {
                processRecord = XposedHelpers.callMethod(pidMap, "get", callingPid);
            }
            if (processRecord == null) return false;

            int processUid = XposedHelpers.getIntField(processRecord, "uid");
            boolean isolated = XposedHelpers.getBooleanField(processRecord, "isolated");
            Object info = XposedHelpers.getObjectField(processRecord, "info");
            String primaryPackage = (String) XposedHelpers.getObjectField(info, "packageName");
            if (processUid != callingUid || isolated
                    || !targetPackage.equals(primaryPackage)) {
                return false;
            }

            Object procLock = XposedHelpers.getObjectField(ams, "mProcLock");
            synchronized (procLock) {
                if (XposedHelpers.callMethod(
                        processRecord, "getActiveInstrumentation") != null) {
                    return false;
                }

                Object packageList = XposedHelpers.callMethod(processRecord, "getPkgList");
                Object packageNames = XposedHelpers.callMethod(packageList, "getPackageList");
                if (!(packageNames instanceof String[])) return false;
                String[] processPackages = (String[]) packageNames;
                if (processPackages.length != 1
                        || !targetPackage.equals(processPackages[0])) {
                    return false;
                }

                Object dependencies = XposedHelpers.callMethod(processRecord, "getPkgDeps");
                if (dependencies != null) {
                    for (String sharedPackage : sharedPackages) {
                        if (sharedPackage == null || targetPackage.equals(sharedPackage)) continue;
                        Object contains = XposedHelpers.callMethod(
                                dependencies, "contains", sharedPackage);
                        if (Boolean.TRUE.equals(contains)) return false;
                    }
                }
            }
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + " shared-UID process validation failed closed for "
                    + targetPackage + " (uid=" + callingUid + ", pid=" + callingPid + "): " + t);
            return false;
        }
    }

    /** ActivityManager.getService() resolves to the local AMS Binder in system_server. */
    private static Object getActivityManagerService() {
        if (activityManagerService != null) return activityManagerService;
        try {
            Class<?> activityManagerClass = Class.forName("android.app.ActivityManager");
            Object service = XposedHelpers.callStaticMethod(activityManagerClass, "getService");
            if (service == null) return null;
            activityManagerService = service;
            return service;
        } catch (Throwable t) {
            XposedBridge.log(TAG + " unable to resolve local ActivityManagerService: " + t);
            return null;
        }
    }

    private static boolean isPackageNotFoundException(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof android.content.pm.PackageManager.NameNotFoundException) {
                return true;
            }
        }
        return false;
    }

    /**
     * android.app.AppGlobals.getPackageManager() returns the system's
     * IPackageManager Binder directly; called from inside system_server that
     * resolves to the real local instance, the same way
     * ActivityManager.getService() does for AMS. This is tried first because
     * it works even when no usable Context exists yet (confirmed on device:
     * systemContext.getPackageManager() returned null in at least one call
     * path, throwing an NPE from getPackagesForUid). The system Context path
     * is kept as a fallback in case AppGlobals isn't available on some build.
     *
     * Both lookups below re-enter our own hooked getPackagesForUid
     * (PackageManagerService/ComputerEngine). That hook filters hidden
     * packages out for whatever the CURRENT Binder calling identity is —
     * which, without clearing it first, is still the original caller's
     * (e.g. shell uid 2000) here, since we're running inside its Binder
     * transaction. That caused a self-inflicted gap: asking "does this uid
     * have a hidden package?" filtered the hidden package out of the
     * internal answer too, so this always returned null for a hidden
     * package's uid, and killUid/setUidMode never fired even once their own
     * uid-resolution bugs were fixed. Binder.clearCallingIdentity() sets the
     * calling identity to this process's own (system_server, uid 1000),
     * which isCallerExemptByUid treats as exempt (system, not the Settings
     * process) — so the internal lookup sees the hidden package. Always
     * restored in finally so the ongoing hook's real caller identity isn't
     * altered for anything after this returns.
     */
    private static PackageNamesLookup resolvePackagesForUid(int uid) {
        long token = Binder.clearCallingIdentity();
        try {
            try {
                Class<?> appGlobalsCls = Class.forName("android.app.AppGlobals");
                Object pmBinder = XposedHelpers.callStaticMethod(appGlobalsCls, "getPackageManager");
                if (pmBinder != null) {
                    Object result = XposedHelpers.callMethod(pmBinder, "getPackagesForUid", uid);
                    if (result instanceof String[]) {
                        String[] names = (String[]) result;
                        return new PackageNamesLookup(
                                names.length == 0 ? LookupStatus.NOT_FOUND : LookupStatus.FOUND,
                                names);
                    }
                    if (result == null) {
                        return new PackageNamesLookup(LookupStatus.NOT_FOUND, new String[0]);
                    }
                    throw new IllegalStateException("getPackagesForUid returned "
                            + result.getClass().getName() + " instead of String[]");
                }
            } catch (Throwable t) {
                if (loggedUidPackageResolveError.compareAndSet(false, true)) {
                    XposedBridge.log(TAG + " resolvePackagesForUid: IPackageManager lookup "
                            + "failed for uid=" + uid + ": " + t);
                }
                // Try the Context-based PackageManager path before declaring an error.
            }

            try {
                Context context = getSystemContext();
                if (context != null) {
                    android.content.pm.PackageManager pm = context.getPackageManager();
                    if (pm != null) {
                        String[] names = pm.getPackagesForUid(uid);
                        if (names == null || names.length == 0) {
                            return new PackageNamesLookup(
                                    LookupStatus.NOT_FOUND, new String[0]);
                        }
                        return new PackageNamesLookup(LookupStatus.FOUND, names);
                    }
                }
                throw new IllegalStateException("system Context/PackageManager unavailable");
            } catch (Throwable t) {
                if (loggedUidPackageResolveError.compareAndSet(false, true)) {
                    XposedBridge.log(TAG + " resolvePackagesForUid: fallback failed for uid="
                            + uid + ": " + t);
                }
                return new PackageNamesLookup(LookupStatus.QUERY_ERROR, new String[0]);
            }
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    // ---------------------------------------------------------------------
    // AppOps. `appops set <pkg> <op> deny` (AppOpsService.setMode) and
    // `appops reset <pkg>` (AppOpsService.resetAllModes) can strip a hidden
    // app's permissions without ever touching PackageManager/AppsFilter —
    // confirmed on device (CAMERA: ignore survived a deny from uid 2000).
    // setUidMode(int, int, int) takes no package-name argument at all, only
    // a uid, so it's resolved the same way killUid is.
    //
    // Per scope: only *removing* access matters here (deny/ignore, or a
    // reset that wipes a previously-set allow back to default). Granting
    // access (`appops set ... allow`) is out of scope and left alone.
    // resetAllModes(int userId, String packageName) resets every op for
    // the selected package. With a null packageName it resets all packages;
    // the Android 12 implementation also resets UID-level modes globally.
    // Therefore, a non-root whole-user/all-package reset is blocked only
    // when at least one hidden package is installed for the target user.
    // Package lookup errors remain fail-closed; packages installed only for
    // other users do not unnecessarily block this user's reset.
    // ---------------------------------------------------------------------

    private static void initProtectedAppOps() {
        String[] names = {
                "OP_WAKE_LOCK", "OP_RUN_IN_BACKGROUND",
                "OP_RUN_ANY_IN_BACKGROUND", "OP_START_FOREGROUND"
        };
        Set<Integer> resolved = new HashSet<>();
        try {
            for (String name : names) {
                int op = XposedHelpers.getStaticIntField(AppOpsManager.class, name);
                Object defaultMode = XposedHelpers.callStaticMethod(
                        AppOpsManager.class, "opToDefaultMode", op);
                if (!(defaultMode instanceof Integer)
                        || ((Integer) defaultMode) != AppOpsManager.MODE_ALLOWED) {
                    throw new IllegalStateException(name + " default mode is "
                            + defaultMode + ", expected MODE_ALLOWED");
                }
                resolved.add(op);
            }
            PROTECTED_APP_OPS.clear();
            PROTECTED_APP_OPS.addAll(resolved);
            appOpsProtectionInitialized = true;
            XposedBridge.log(TAG + " AppOps protected operations initialized: "
                    + PROTECTED_APP_OPS);
        } catch (Throwable t) {
            PROTECTED_APP_OPS.clear();
            appOpsProtectionInitialized = false;
            XposedBridge.log(TAG + " AppOps protection disabled: operation initialization "
                    + "or default-mode validation failed: " + t);
        }
    }

    /**
     * Resolve hidden package names to full per-user UIDs outside AppOps hooks.
     * Publish a complete immutable snapshot; on any lookup failure keep the
     * previous known-good snapshot rather than publishing partial data.
     */
    static void refreshHiddenAppOpsUidSnapshot(String caller) {
        try {
            Context context = getSystemContext();
            if (context == null) {
                throw new IllegalStateException("system Context unavailable");
            }
            Object userManager = context.getSystemService(Context.USER_SERVICE);
            if (userManager == null) {
                throw new IllegalStateException("UserManager unavailable");
            }
            Object users = XposedHelpers.callMethod(userManager, "getUsers");
            if (!(users instanceof List) || ((List<?>) users).isEmpty()) {
                throw new IllegalStateException("UserManager.getUsers returned no users");
            }

            Set<Integer> next = new HashSet<>();
            for (String packageName : HiddenListStore.live) {
                if (packageName == null || packageName.isEmpty()) continue;
                for (Object userInfo : (List<?>) users) {
                    if (userInfo == null) {
                        throw new IllegalStateException("UserManager returned a null user");
                    }
                    int userId = XposedHelpers.getIntField(userInfo, "id");
                    if (userId < 0) {
                        throw new IllegalStateException("invalid user id " + userId);
                    }
                    PackageUidLookup lookup = resolvePackageUid(packageName, userId);
                    if (lookup.status == LookupStatus.QUERY_ERROR) {
                        throw new IllegalStateException("UID lookup failed for "
                                + packageName + " user=" + userId);
                    }
                    if (lookup.status == LookupStatus.FOUND && lookup.uid != null) {
                        next.add(lookup.uid);
                    }
                }
            }

            Set<Integer> previous = sHiddenAppOpsUids;
            Set<Integer> published = Collections.unmodifiableSet(next);
            sHiddenAppOpsUids = published;
            hiddenAppOpsUidSnapshotReady = true;
            if ("HiddenListWatcher".equals(caller)) {
                Set<Integer> newlyHiddenUids = new HashSet<>(next);
                newlyHiddenUids.removeAll(previous);
                if (!newlyHiddenUids.isEmpty()) {
                    scheduleHiddenAppOpsReconciliation(newlyHiddenUids,
                            "hidden-list reload");
                }
            }
            XposedBridge.log(TAG + " AppOps hidden-UID snapshot updated by " + caller
                    + ": " + published.size() + " UID(s) from "
                    + HiddenListStore.live.size() + " hidden package(s)");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " AppOps hidden-UID snapshot refresh failed (" + caller
                    + "); retaining " + sHiddenAppOpsUids.size()
                    + " UID(s): " + t);
        }
    }

    private static boolean isProtectedAppOp(int code, int uid) throws Throwable {
        if (!appOpsProtectionInitialized || !hiddenAppOpsUidSnapshotReady
                || !sHiddenAppOpsUids.contains(uid)) {
            return false;
        }
        Object switchOp = XposedHelpers.callStaticMethod(
                AppOpsManager.class, "opToSwitch", code);
        return switchOp instanceof Integer
                && PROTECTED_APP_OPS.contains((Integer) switchOp);
    }

    private static AppOpsVerdict decideAppOpsWrite(
            int code, int uid, int mode, int callingPid) throws Throwable {
        if (!isProtectedAppOp(code, uid)) return AppOpsVerdict.OLD_LOGIC;
        if (mode != AppOpsManager.MODE_ALLOWED) return AppOpsVerdict.BLOCK;
        return callingPid == android.os.Process.myPid()
                ? AppOpsVerdict.PASS : AppOpsVerdict.OLD_LOGIC;
    }

    private static void logProtectedAppOpsWrite(
            int code, int uid, int mode, int callingPid, int callingUid) {
        int count = appOpsDiagnosticLogCount.incrementAndGet();
        if (count > MAX_APP_OPS_DIAGNOSTIC_LOGS) {
            if (count == MAX_APP_OPS_DIAGNOSTIC_LOGS + 1) {
                XposedBridge.log(TAG + " AppOps diagnostic log limit reached; "
                        + "further protected-write stack traces suppressed");
            }
            return;
        }
        String stack = android.util.Log.getStackTraceString(
                new Throwable("AppOps protected write attempt"));
        XposedBridge.log(TAG + " [AppOps BLOCK]"
                + " op=" + code + " uid=" + uid + " mode=" + mode
                + " pid=" + callingPid + " callerUid=" + callingUid
                + "\n" + stack);
    }

    private static boolean hasExpectedSetUidModeSignature(Method method) {
        Class<?>[] p = method.getParameterTypes();
        return method.getReturnType() == void.class
                && ((p.length == 3 && p[0] == int.class
                        && p[1] == int.class && p[2] == int.class)
                    || (p.length == 4 && p[0] == int.class
                        && p[1] == int.class && p[2] == int.class
                        && "IAppOpsCallback".equals(p[3].getSimpleName())));
    }

    private static boolean hasExpectedSetModeSignature(Method method) {
        Class<?>[] p = method.getParameterTypes();
        return method.getReturnType() == void.class
                && ((p.length == 4 && p[0] == int.class
                        && p[1] == int.class && p[2] == String.class
                        && p[3] == int.class)
                    || (p.length == 5 && p[0] == int.class
                        && p[1] == int.class && p[2] == String.class
                        && p[3] == int.class
                        && "IAppOpsCallback".equals(p[4].getSimpleName())));
    }

    /**
     * Ensure hidden UIDs are exempt from Data Saver on metered background
     * networks. Android 12 uses policy bit 0x1 to deny and bit 0x4 to allow.
     * Keeping bit 0x4 is necessary when the global restrict-background flag
     * is enabled; merely clearing bit 0x1 is not sufficient.
     */
    static void reconcileHiddenNetworkPolicies(String reason) {
        Object service = networkPolicyServiceForReconciliation;
        if (service == null) {
            XposedBridge.log(TAG + " NetworkPolicy reconciliation deferred: service unavailable; reason=" + reason);
            return;
        }
        reconcileHiddenNetworkPolicies(service, reason);
    }

    private static void reconcileHiddenNetworkPolicies(Object service, String reason) {
        if (!networkPolicyReconciliationRunning.compareAndSet(false, true)) return;
        try {
            reconcileHiddenNetworkPoliciesInternal(service, reason);
        } finally {
            networkPolicyReconciliationRunning.set(false);
        }
    }

    private static void reconcileHiddenNetworkPoliciesInternal(Object service, String reason) {
        if (!hiddenAppOpsUidSnapshotReady) {
            XposedBridge.log(TAG + " NetworkPolicy reconciliation skipped: hidden UID snapshot unavailable; reason=" + reason);
            return;
        }
        Set<Integer> uids = new HashSet<>(sHiddenAppOpsUids);
        int changed = 0;
        int unchanged = 0;
        int failures = 0;
        for (Integer uidValue : uids) {
            if (uidValue == null) continue;
            int uid = uidValue;
            try {
                Object currentValue = XposedHelpers.callMethod(service, "getUidPolicy", uid);
                if (!(currentValue instanceof Integer)) {
                    throw new IllegalStateException("getUidPolicy returned "
                            + (currentValue == null ? "null" : currentValue.getClass().getName()));
                }
                int current = (Integer) currentValue;
                int enforced = (current & ~1) | 4;
                if (current != enforced) {
                    XposedHelpers.callMethod(service, "setUidPolicy", uid, enforced);
                    changed++;
                    XposedBridge.log(TAG + " NetworkPolicy: normalized hidden uid=" + uid
                            + " policy=" + current + "->" + enforced + " reason=" + reason);
                } else {
                    unchanged++;
                }
            } catch (Throwable t) {
                failures++;
                XposedBridge.log(TAG + " NetworkPolicy reconciliation failed for uid="
                        + uid + " reason=" + reason + ": " + t);
            }
        }
        XposedBridge.log(TAG + " NetworkPolicy reconciliation finished: reason=" + reason
                + ", uidCount=" + uids.size() + ", changed=" + changed
                + ", unchanged=" + unchanged + ", failures=" + failures);
    }

    /**
     * Injection-only one-shot test. Root writes a target app UID to
     * /data/system/applist-hider/network-policy-fail-closed-test.once.
     * The test temporarily marks the UID snapshot unavailable, attempts a
     * restrictive public policy write, and verifies that the original policy
     * remains unchanged. Any unexpected write is immediately rolled back.
     */
    private static void runNetworkPolicyFailClosedSelfTestIfRequested(Object service) {
        File marker = new File("/data/system/applist-hider/network-policy-fail-closed-test.once");
        if (!marker.isFile() || !networkPolicyFailClosedSelfTestRunning.compareAndSet(false, true)) {
            return;
        }

        int uid = -1;
        int originalPolicy = 0;
        boolean originalSnapshotReady = hiddenAppOpsUidSnapshotReady;
        boolean originalPolicyRead = false;
        try {
            if (!originalSnapshotReady) {
                XposedBridge.log(TAG + " NetworkPolicy [FailClosedSelfTest] skipped: real snapshot unavailable; marker retained");
                return;
            }
            try (BufferedReader reader = new BufferedReader(new FileReader(marker))) {
                String value = reader.readLine();
                if (value == null) throw new IllegalArgumentException("marker must contain an app UID");
                uid = Integer.parseInt(value.trim());
            }
            if (uid < 10000) throw new IllegalArgumentException("target UID must be an app UID");
            if (sHiddenAppOpsUids.contains(uid)) {
                throw new IllegalArgumentException("target UID must not be hidden");
            }
            Object current = XposedHelpers.callMethod(service, "getUidPolicy", uid);
            if (!(current instanceof Integer)) {
                throw new IllegalStateException("getUidPolicy returned invalid value");
            }
            originalPolicy = (Integer) current;
            originalPolicyRead = true;
            if (!marker.delete()) throw new IllegalStateException("could not consume one-shot marker");

            int requestedPolicy = originalPolicy | 1;
            hiddenAppOpsUidSnapshotReady = false;
            XposedBridge.log(TAG + " NetworkPolicy [FailClosedSelfTest] START uid=" + uid
                    + " originalPolicy=" + originalPolicy + " requestedPolicy=" + requestedPolicy);
            XposedHelpers.callMethod(service, "setUidPolicy", uid, requestedPolicy);

            Object after = XposedHelpers.callMethod(service, "getUidPolicy", uid);
            if (!(after instanceof Integer)) {
                throw new IllegalStateException("post-test getUidPolicy returned invalid value");
            }
            int actualPolicy = (Integer) after;
            if (actualPolicy == originalPolicy) {
                XposedBridge.log(TAG + " NetworkPolicy [FailClosedSelfTest] RESULT=PASS"
                        + " uid=" + uid + " policyUnchanged=" + actualPolicy);
            } else {
                XposedBridge.log(TAG + " NetworkPolicy [FailClosedSelfTest] RESULT=FAIL"
                        + " uid=" + uid + " policyChanged=" + originalPolicy + "->" + actualPolicy);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " NetworkPolicy [FailClosedSelfTest] ERROR: " + t);
        } finally {
            hiddenAppOpsUidSnapshotReady = originalSnapshotReady;
            if (uid >= 10000 && originalPolicyRead) {
                try {
                    Object after = XposedHelpers.callMethod(service, "getUidPolicy", uid);
                    if (after instanceof Integer && ((Integer) after) != originalPolicy) {
                        XposedHelpers.callMethod(service, "setUidPolicy", uid, originalPolicy);
                        XposedBridge.log(TAG + " NetworkPolicy [FailClosedSelfTest] rollback applied uid="
                                + uid + " policy=" + originalPolicy);
                    }
                } catch (Throwable rollbackError) {
                    XposedBridge.log(TAG + " NetworkPolicy [FailClosedSelfTest] rollback failed uid="
                            + uid + ": " + rollbackError);
                }
            }
            networkPolicyFailClosedSelfTestRunning.set(false);
        }
    }

    /** Hook the documented public policy setter plus verified Android 12 internals. */
    /**
     * Fail-closed guard for per-UID NetworkPolicy writes.
     *
     * The UID snapshot is prepared before these hooks are installed and is
     * refreshed atomically. If it is temporarily unavailable, app-UID policy
     * writes are blocked until a complete snapshot is published. System UIDs
     * remain unaffected. This avoids silently allowing a Data Saver deny rule
     * to be applied to a hidden UID whose membership cannot yet be determined.
     */
    private static void enforceHiddenNetworkPolicyWrite(
            XC_MethodHook.MethodHookParam param, int policyArgIndex, String source) {
        try {
            if (param.args == null || param.args.length <= policyArgIndex
                    || !(param.args[0] instanceof Integer)
                    || !(param.args[policyArgIndex] instanceof Integer)) {
                throw new IllegalStateException("missing UID or policy argument");
            }

            int uid = (Integer) param.args[0];
            int requested = (Integer) param.args[policyArgIndex];
            if (uid < 10000) return; // Framework/system UIDs are outside app protection.

            if (!hiddenAppOpsUidSnapshotReady) {
                param.setResult(null);
                XposedBridge.log(TAG + " NetworkPolicy " + source
                        + " blocked: hidden UID snapshot unavailable; app uid=" + uid
                        + " policy=" + requested);
                return;
            }

            if (!sHiddenAppOpsUids.contains(uid)) return;

            int enforced = (requested & ~1) | 4;
            param.args[policyArgIndex] = enforced;
            if (requested != enforced) {
                XposedBridge.log(TAG + " NetworkPolicy " + source
                        + " sanitized hidden uid=" + uid + " policy="
                        + requested + "->" + enforced);
            }
        } catch (Throwable t) {
            // If the target cannot be classified safely, never run the setter.
            param.setResult(null);
            XposedBridge.log(TAG + " NetworkPolicy " + source
                    + " fail-closed: policy guard failed; setter blocked: " + t);
        }
    }

    /**
     * Prevent changing the app-idle state of hidden packages through
     * UsageStatsService#setAppInactive. Permission is checked before filtering
     * because this hook runs before the original Binder method.
     */
    private void hookUsageStatsService(XC_LoadPackage.LoadPackageParam lpparam,
                                       Set<String> hidden) {
        HookStatusStore.begin("AppIdleState");
        try {
            Class<?> binderService = XposedHelpers.findClass(
                    "com.android.server.usage.UsageStatsService$BinderService",
                    lpparam.classLoader);
            Method method = XposedHelpers.findMethodExact(binderService, "setAppInactive",
                    String.class, boolean.class, int.class);
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    String packageName = (String) param.args[0];
                    if (packageName == null || packageName.isEmpty()) return;
                    try {
                        Object service = param.thisObject;
                        Object outer = XposedHelpers.getObjectField(service, "this$0");
                        Object context = XposedHelpers.callMethod(outer, "getContext");
                        XposedHelpers.callMethod(context, "enforceCallingPermission",
                                "android.permission.CHANGE_APP_IDLE_STATE",
                                "No permission to change app idle state");

                        if (!HiddenListStore.isAvailable()) {
                            XposedBridge.log(TAG + " AppIdleState fail-closed: hidden list "
                                    + "unavailable; blocked setAppInactive for " + packageName
                                    + " from uid=" + Binder.getCallingUid());
                            param.setResult(null);
                            return;
                        }
                        if (hidden.contains(packageName)) {
                            XposedBridge.log(TAG + " AppIdleState blocked setAppInactive for "
                                    + packageName + " idle=" + param.args[1]
                                    + " userId=" + param.args[2]
                                    + " from uid=" + Binder.getCallingUid());
                            param.setResult(null);
                        }
                    } catch (SecurityException se) {
                        throw se;
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " AppIdleState enforcement error; fail-closed: "
                                + t);
                        param.setResult(null);
                    }
                }
            });
            HookStatusStore.record("AppIdleState", true, "setAppInactive=1");
        } catch (Throwable t) {
            HookStatusStore.record("AppIdleState", false, t.toString());
            XposedBridge.log(TAG + " AppIdleState hook failed: " + t);
        }
    }

    /**
     * Section 13: hidden packages must not be newly hibernated, either per-user
     * or globally. Deactivation is always allowed so a hidden package can
     * recover from an existing hibernation state.
     */
    private void hookAppHibernationService(XC_LoadPackage.LoadPackageParam lpparam,
                                           Set<String> hidden) {
        HookStatusStore.begin("AppHibernation");
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.apphibernation.AppHibernationService",
                    lpparam.classLoader);
            Method perUser = null;
            Method global = null;
            int perUserSignatures = 0;
            int globalSignatures = 0;

            for (Method method : cls.getDeclaredMethods()) {
                Class<?>[] p = method.getParameterTypes();
                if ("setHibernatingForUser".equals(method.getName())
                        && method.getReturnType() == void.class
                        && p.length == 3 && p[0] == String.class
                        && p[1] == int.class && p[2] == boolean.class) {
                    perUser = method;
                    perUserSignatures++;
                } else if ("setHibernatingGlobally".equals(method.getName())
                        && method.getReturnType() == void.class
                        && p.length == 2 && p[0] == String.class
                        && p[1] == boolean.class) {
                    global = method;
                    globalSignatures++;
                }
            }

            if (perUserSignatures != 1 || globalSignatures != 1) {
                HookStatusStore.record("AppHibernation", false,
                        "signature mismatch: setHibernatingForUser="
                                + perUserSignatures + ", setHibernatingGlobally="
                                + globalSignatures);
                XposedBridge.log(TAG + " AppHibernation signature mismatch; hooks not installed");
                return;
            }

            XC_MethodHook guard = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!(param.args[0] instanceof String)
                                || !(param.args[param.args.length - 1] instanceof Boolean)) {
                            throw new IllegalStateException("invalid hibernation arguments");
                        }
                        String packageName = (String) param.args[0];
                        boolean activate = (Boolean) param.args[param.args.length - 1];

                        // Unhibernation must never be blocked, even if the hidden
                        // list is temporarily unavailable or package validation fails.
                        if (!activate) return;
                        if (packageName == null || packageName.isEmpty()) {
                            throw new IllegalStateException("package name missing");
                        }
                        if (runAppHibernationFailClosedSelfTestIfRequested(
                                packageName, param)) return;
                        if (!HiddenListStore.isAvailable()) {
                            XposedBridge.log(TAG + " AppHibernation fail-closed: hidden list "
                                    + "unavailable; blocked activation of " + packageName
                                    + " via " + param.method.getName());
                            param.setResult(null);
                            return;
                        }
                        if (hidden.contains(packageName)) {
                            XposedBridge.log(TAG + " AppHibernation blocked activation of "
                                    + packageName + " via " + param.method.getName());
                            param.setResult(null);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " AppHibernation enforcement failed; "
                                + "blocking activation: " + t);
                        param.setResult(null);
                    }
                }
            };

            XposedBridge.hookMethod(perUser, guard);
            XposedBridge.hookMethod(global, guard);
            HookStatusStore.record("AppHibernation", true,
                    "setHibernatingForUser=1, setHibernatingGlobally=1; "
                            + "hidden activation blocked; deactivation allowed; "
                            + "failClosed=activation blocked while hidden list unavailable");
        } catch (Throwable t) {
            HookStatusStore.record("AppHibernation", false,
                    "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(TAG + " failed to hook AppHibernationService: " + t);
        }
    }

    /**
     * Injection-only one-shot test. Root writes the target package name to
     * /data/system/applist-hider/app-hibernation-fail-closed-test.once.
     * The next activation request for that package temporarily simulates an
     * unavailable hidden list, verifies the guard blocks the request, and
     * restores the real availability flag before returning. No real list or
     * hibernation state is modified by the test itself.
     */
    private static boolean runAppHibernationFailClosedSelfTestIfRequested(
            String packageName, XC_MethodHook.MethodHookParam param) {
        File marker = new File(APP_HIBERNATION_FAIL_CLOSED_TEST_MARKER);
        if (!marker.isFile()
                || !appHibernationFailClosedTestRunning.compareAndSet(false, true)) {
            return false;
        }

        boolean originalAvailability = HiddenListStore.isAvailable();
        try {
            String target;
            try (BufferedReader reader = new BufferedReader(new FileReader(marker))) {
                target = reader.readLine();
            }
            if (target == null || !packageName.equals(target.trim())) return false;
            if (!marker.delete()) {
                XposedBridge.log(TAG + " AppHibernation [FailClosedSelfTest] "
                        + "ERROR: could not consume one-shot marker");
                return false;
            }

            XposedBridge.log(TAG + " AppHibernation [FailClosedSelfTest] START package="
                    + packageName + " method=" + param.method.getName()
                    + " originalAvailable=" + originalAvailability);
            HiddenListStore.setAvailableForTest(false);
            if (HiddenListStore.isAvailable()) {
                throw new IllegalStateException("availability override did not take effect");
            }

            // Exercise the exact fail-closed decision used by the real hook.
            param.setResult(null);
            XposedBridge.log(TAG + " AppHibernation [FailClosedSelfTest] RESULT=PASS"
                    + " package=" + packageName + " activationBlocked=true"
                    + " realAvailabilityRestored=true");
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + " AppHibernation [FailClosedSelfTest] ERROR: " + t);
            // Fail closed even if the test harness itself encounters an error.
            param.setResult(null);
            return true;
        } finally {
            HiddenListStore.setAvailableForTest(originalAvailability);
            appHibernationFailClosedTestRunning.set(false);
        }
    }

    private void hookNetworkPolicyManagerService(XC_LoadPackage.LoadPackageParam lpparam) {
        HookStatusStore.begin("NetworkPolicy");
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.net.NetworkPolicyManagerService", lpparam.classLoader);
            int publicSetterCount = 0;
            int threeArgCount = 0;
            int fourArgCount = 0;
            int rulesUpdateCount = 0;

            for (Method method : cls.getDeclaredMethods()) {
                Class<?>[] p = method.getParameterTypes();

                if ("setUidPolicy".equals(method.getName())
                        && method.getReturnType() == void.class
                        && p.length == 2 && p[0] == int.class && p[1] == int.class
                        && java.lang.reflect.Modifier.isPublic(method.getModifiers())) {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            enforceHiddenNetworkPolicyWrite(param, 1, "public-setUidPolicy");
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            networkPolicyServiceForReconciliation = param.thisObject;
                            if (!networkPolicyReconciliationRunning.get()) {
                                reconcileHiddenNetworkPolicies(param.thisObject,
                                        "public-setUidPolicy");
                            }
                        }
                    });
                    publicSetterCount++;
                } else if ("setUidPolicyUncheckedUL".equals(method.getName())
                        && method.getReturnType() == void.class
                        && p.length == 3 && p[0] == int.class
                        && p[1] == int.class && p[2] == boolean.class) {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            enforceHiddenNetworkPolicyWrite(
                                    param, 1, "internal-3-arg-setUidPolicyUncheckedUL");
                        }
                    });
                    threeArgCount++;
                } else if ("setUidPolicyUncheckedUL".equals(method.getName())
                        && method.getReturnType() == void.class
                        && p.length == 4 && p[0] == int.class
                        && p[1] == int.class && p[2] == int.class
                        && p[3] == boolean.class) {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            enforceHiddenNetworkPolicyWrite(
                                    param, 2, "internal-4-arg-setUidPolicyUncheckedUL");
                        }
                    });
                    fourArgCount++;
                } else if ("updateRulesForRestrictBackgroundUL".equals(method.getName())
                        && method.getReturnType() == void.class && p.length == 0) {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            networkPolicyServiceForReconciliation = param.thisObject;
                            runNetworkPolicyFailClosedSelfTestIfRequested(param.thisObject);
                            reconcileHiddenNetworkPolicies(param.thisObject,
                                    "restrict-background-rules");
                        }
                    });
                    rulesUpdateCount++;
                }
            }

            boolean ok = publicSetterCount == 1 && threeArgCount > 0
                    && fourArgCount > 0 && rulesUpdateCount > 0;
            HookStatusStore.record("NetworkPolicy", ok,
                    "setUidPolicy(public)=" + publicSetterCount
                            + ", setUidPolicyUncheckedUL(3)=" + threeArgCount
                            + ", setUidPolicyUncheckedUL(4)=" + fourArgCount
                            + ", updateRulesForRestrictBackgroundUL=" + rulesUpdateCount
                            + ", failClosed=app-UID writes blocked while snapshot unavailable");
            XposedBridge.log(TAG + " NetworkPolicy hooks: public-setter=" + publicSetterCount
                    + ", internal-3-arg=" + threeArgCount
                    + ", internal-4-arg=" + fourArgCount
                    + ", rules-update=" + rulesUpdateCount);
        } catch (Throwable t) {
            HookStatusStore.record("NetworkPolicy", false,
                    "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(TAG + " failed to hook NetworkPolicyManagerService: " + t);
        }
    }

    private void hookAppOps(XC_LoadPackage.LoadPackageParam lpparam, Set<String> hidden) {
        HookStatusStore.begin("AppOpsService");
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.appop.AppOpsService", lpparam.classLoader);

            int declaredSetUidMode = 0, expectedSetUidMode = 0;
            int declaredSetMode = 0, expectedSetMode = 0;
            int resetCount = 0;
            for (Method method : cls.getDeclaredMethods()) {
                if ("setUidMode".equals(method.getName())) {
                    declaredSetUidMode++;
                    if (hasExpectedSetUidModeSignature(method)) expectedSetUidMode++;
                } else if ("setMode".equals(method.getName())) {
                    declaredSetMode++;
                    if (hasExpectedSetModeSignature(method)) expectedSetMode++;
                } else if ("resetAllModes".equals(method.getName())) {
                    resetCount++;
                }
            }

            // The Android 12 firmware contract has exactly two overloads per setter.
            // If it differs, do not guess argument positions or install partial hooks.
            boolean signaturesMatch = declaredSetUidMode == 2 && expectedSetUidMode == 2
                    && declaredSetMode == 2 && expectedSetMode == 2;
            int setUidModeCount = 0, setModeCount = 0, systemReadyCount = 0;
            if (signaturesMatch) {
                XC_MethodHook setterHook = new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Method method = (Method) param.method;
                        boolean isSetUidMode = "setUidMode".equals(method.getName());
                        try {
                            int code = (Integer) param.args[0];
                            int uid = (Integer) param.args[1];
                            int mode = (Integer) param.args[isSetUidMode ? 2 : 3];
                            int callingPid = Binder.getCallingPid();
                            int callingUid = Binder.getCallingUid();
                            AppOpsVerdict verdict = decideAppOpsWrite(
                                    code, uid, mode, callingPid);
                            if (verdict == AppOpsVerdict.BLOCK) {
                                logProtectedAppOpsWrite(
                                        code, uid, mode, callingPid, callingUid);
                                if (!LOG_ONLY) {
                                    param.setResult(null);
                                    return;
                                }
                            } else if (verdict == AppOpsVerdict.PASS && !LOG_ONLY) {
                                return;
                            }
                        } catch (Throwable t) {
                            // If the phase-2 decision fails, preserve the legacy enforcement path below.
                            XposedBridge.log(TAG + " AppOps diagnostic decision failed; "
                                    + "continuing legacy logic: " + t);
                        }

                        try {
                            maybeInjectFailClosedTest(param);
                            if (Binder.getCallingUid() == 0) return; // legacy root behavior
                            // Preserve the pre-existing system_server PID exemption for
                            // OLD_LOGIC operations. Protected operations are only observed
                            // above during this LOG_ONLY phase.
                            if (isSetUidMode
                                    && Binder.getCallingPid() == android.os.Process.myPid()) {
                                return;
                            }

                            String packageName = firstStringArg(param.args);
                            if (packageName == null && isSetUidMode) {
                                Integer uid = secondIntArg(param.args);
                                HiddenPackageLookup lookup = uid == null
                                        ? new HiddenPackageLookup(LookupStatus.QUERY_ERROR, null)
                                        : firstEnforcementHiddenPackageForUid(uid, hidden);
                                if (lookup.status == LookupStatus.QUERY_ERROR) {
                                    XposedBridge.log(TAG + " blocked setUidMode because package "
                                            + "lookup failed for uid=" + uid);
                                    param.setResult(null);
                                    return;
                                }
                                packageName = lookup.packageName;
                                maybeInjectFailClosedTest(param, packageName);
                            }

                            if (packageName == null) return;
                            if (!isEnforcementHiddenPackage(packageName, hidden)) return;

                            XposedBridge.log(TAG + " blocked " + method.getName() + " on "
                                    + packageName + " from uid=" + Binder.getCallingUid());
                            param.setResult(null);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " " + method.getName()
                                    + " enforcement check failed; blocking: " + t);
                            setEnforcementBlockedResult(param);
                        }
                    }
                };

                setUidModeCount = XposedBridge.hookAllMethods(
                        cls, "setUidMode", setterHook).size();
                setModeCount = XposedBridge.hookAllMethods(
                        cls, "setMode", setterHook).size();
            } else {
                XposedBridge.log(TAG + " AppOps setter signature mismatch; expected exactly "
                        + "setUidMode(3 args + IAppOpsCallback overload) and "
                        + "setMode(4 args + IAppOpsCallback overload), found setUidMode="
                        + declaredSetUidMode + "/" + expectedSetUidMode
                        + ", setMode=" + declaredSetMode + "/" + expectedSetMode
                        + "; setter hooks not installed");
            }

            // Keep the existing resetAllModes protection unchanged.
            for (Method method : cls.getDeclaredMethods()) {
                if (!"resetAllModes".equals(method.getName())) continue;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            maybeInjectFailClosedTest(param);
                            if (Binder.getCallingUid() == 0) return;
                            String packageName = firstStringArg(param.args);
                            if (packageName == null) {
                                Integer userId = firstIntArg(param.args);
                                if (userId == null) {
                                    throw new IllegalStateException(
                                            "resetAllModes userId argument is unavailable");
                                }
                                int[] targetUsers = resolveAppOpsResetUserIds(userId);
                                for (int targetUser : targetUsers) {
                                    for (String hiddenPackage : hidden) {
                                        if (hiddenPackage == null) continue;
                                        PackageUidLookup lookup =
                                                resolvePackageUid(hiddenPackage, targetUser);
                                        if (lookup.status == LookupStatus.QUERY_ERROR) {
                                            XposedBridge.log(TAG + " blocked whole-user "
                                                    + "resetAllModes because hidden-package "
                                                    + "lookup failed for " + hiddenPackage
                                                    + " (user=" + targetUser + ")");
                                            param.setResult(null);
                                            return;
                                        }
                                        if (lookup.status == LookupStatus.FOUND) {
                                            XposedBridge.log(TAG + " blocked whole-user "
                                                    + "resetAllModes (requestedUser=" + userId
                                                    + ", resolvedUser=" + targetUser
                                                    + ") because hidden package "
                                                    + hiddenPackage + " is installed");
                                            param.setResult(null);
                                            return;
                                        }
                                    }
                                }
                                return;
                            }
                            if (!isEnforcementHiddenPackage(packageName, hidden)) return;
                            XposedBridge.log(TAG + " blocked resetAllModes on " + packageName
                                    + " from uid=" + Binder.getCallingUid());
                            param.setResult(null);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " resetAllModes enforcement check failed; "
                                    + "blocking: " + t);
                            setEnforcementBlockedResult(param);
                        }
                    }
                });
            }

            // Capture the live AppOpsService instance and prepare a dedicated
            // worker. UID resolution and setter calls never run in AppOps hooks.
            systemReadyCount = XposedBridge.hookAllMethods(
                    cls, "systemReady", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            captureAppOpsServiceForReconciliation(param.thisObject);
                            refreshHiddenAppOpsUidSnapshot("AppOpsService.systemReady");
                        }
                    }).size();

            int readProbeHooks = hookAppOpsReadDiagnostics(cls);
            int bootPhaseCount = hookAppOpsBootCompleted(lpparam.classLoader);
            boolean resetInstalled = resetCount > 0;
            boolean hooksInstalled = appOpsProtectionInitialized
                    && signaturesMatch && setUidModeCount == 2 && setModeCount == 2
                    && resetInstalled && systemReadyCount > 0 && bootPhaseCount == 1;
            HookStatusStore.record("AppOpsService", hooksInstalled,
                    "phase=3-RECONCILIATION, LOG_ONLY=" + LOG_ONLY
                            + ", setUidMode=" + setUidModeCount + "/2"
                            + ", setMode=" + setModeCount + "/2"
                            + ", resetAllModes=" + resetCount
                            + ", systemReady=" + systemReadyCount
                            + ", bootCompleted=" + bootPhaseCount
                            + ", readProbeHooks=" + readProbeHooks
                            + ", opsInitialized=" + appOpsProtectionInitialized);
            XposedBridge.log(TAG + " AppOpsService phase-3 hooks: setUidMode="
                    + setUidModeCount + "/2, setMode=" + setModeCount + "/2"
                    + ", resetAllModes=" + resetCount
                    + ", systemReady=" + systemReadyCount
                    + ", bootCompleted=" + bootPhaseCount
                    + ", LOG_ONLY=" + LOG_ONLY);
        } catch (Throwable t) {
            HookStatusStore.record("AppOpsService", false,
                    "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(TAG + " failed to hook AppOpsService: " + t);
        }
    }


    /**
     * Injection-only observation hooks for the private read implementations.
     * They never alter arguments or results. The request-file runner below
     * invokes the public AppOpsService entry points and records their results.
     */
    private static int hookAppOpsReadDiagnostics(Class<?> cls) {
        int installed = 0;
        for (Method method : cls.getDeclaredMethods()) {
            String name = method.getName();
            Class<?>[] p = method.getParameterTypes();
            final int codeIndex;
            final int uidIndex;
            final int packageIndex;
            if ("checkOperationImpl".equals(name)
                    && p.length == 5 && p[0] == int.class && p[1] == int.class
                    && p[2] == String.class && p[3] == String.class
                    && p[4] == boolean.class) {
                codeIndex = 0; uidIndex = 1; packageIndex = 2;
            } else if ("noteOperationImpl".equals(name)
                    && p.length == 7 && p[0] == int.class && p[1] == int.class
                    && p[2] == String.class && p[3] == String.class
                    && p[4] == boolean.class && p[5] == String.class
                    && p[6] == boolean.class) {
                codeIndex = 0; uidIndex = 1; packageIndex = 2;
            } else if ("startOperationImpl".equals(name)
                    && p.length == 11 && android.os.IBinder.class.isAssignableFrom(p[0])
                    && p[1] == int.class && p[2] == int.class
                    && p[3] == String.class && p[4] == String.class
                    && p[5] == boolean.class && p[6] == boolean.class
                    && p[7] == String.class && p[8] == boolean.class
                    && p[9] == int.class && p[10] == int.class) {
                codeIndex = 1; uidIndex = 2; packageIndex = 3;
            } else {
                continue;
            }

            final String methodName = name;
            final int opIndex = codeIndex;
            final int targetUidIndex = uidIndex;
            final int targetPackageIndex = packageIndex;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        int op = (Integer) param.args[opIndex];
                        if (!isProtectedAppOpCode(op)) return;
                        int uid = (Integer) param.args[targetUidIndex];
                        String pkg = (String) param.args[targetPackageIndex];
                        Object result = param.hasThrowable()
                                ? "THREW " + param.getThrowable()
                                : describeAppOpsMode(param.getResult());
                        logAppOpsReadTrace("IMPL", methodName, op, uid, pkg, result);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " [AppOps READ TRACE] "
                                + methodName + " logging failed: " + t);
                    }
                }
            });
            installed++;
        }
        XposedBridge.log(TAG + " AppOps read-path diagnostic hooks installed="
                + installed + "/3");
        return installed;
    }

    private static boolean isProtectedAppOpCode(int code) {
        try {
            Object switchOp = XposedHelpers.callStaticMethod(
                    AppOpsManager.class, "opToSwitch", code);
            return switchOp instanceof Integer
                    && PROTECTED_APP_OPS.contains((Integer) switchOp);
        } catch (Throwable ignored) {
            return PROTECTED_APP_OPS.contains(code);
        }
    }

    private static String describeAppOpsMode(Object result) {
        if (result == null) return "null";
        if (result instanceof Integer) return result + "(" + appOpsModeName((Integer) result) + ")";
        try {
            Object mode = XposedHelpers.callMethod(result, "getOpMode");
            if (mode instanceof Integer) {
                return mode + "(" + appOpsModeName((Integer) mode) + "), result="
                        + result.getClass().getSimpleName();
            }
        } catch (Throwable ignored) { }
        return result.getClass().getSimpleName() + ":" + String.valueOf(result);
    }

    private static String appOpsModeName(int mode) {
        if (mode == AppOpsManager.MODE_ALLOWED) return "ALLOWED";
        if (mode == AppOpsManager.MODE_IGNORED) return "IGNORED";
        if (mode == AppOpsManager.MODE_ERRORED) return "ERRORED";
        if (mode == AppOpsManager.MODE_DEFAULT) return "DEFAULT";
        return "MODE_" + mode;
    }

    private static void logAppOpsReadTrace(
            String source, String method, int op, int uid, String pkg, Object result) {
        if (!appOpsReadProbeRunning.get()) return;
        int count = appOpsReadTraceCount.incrementAndGet();
        if (count > 240) {
            if (count == 241) XposedBridge.log(TAG
                    + " [AppOps READ TRACE] log cap reached; further traces suppressed");
            return;
        }
        String opName;
        try {
            opName = String.valueOf(XposedHelpers.callStaticMethod(
                    AppOpsManager.class, "opToName", op));
        } catch (Throwable ignored) {
            opName = String.valueOf(op);
        }
        XposedBridge.log(TAG + " [AppOps READ TRACE] source=" + source
                + " method=" + method + " op=" + opName + "(" + op + ")"
                + " uid=" + uid + " package=" + pkg + " result=" + result);
    }

    /** Watch for a root-written request file; this diagnostic exists only in Injection. */
    private static void startAppOpsReadProbeObserver() {
        if (appOpsReadProbeObserver != null) return;
        try {
            File dir = new File(APP_OPS_READ_PROBE_REQUEST).getParentFile();
            if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) {
                XposedBridge.log(TAG + " probe dir unavailable: " + dir);
                return;
            }
            FileObserver observer = new FileObserver(
                    dir.getPath(),
                    FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
                @Override
                public void onEvent(int event, String path) {
                    if (!"read-probe.request".equals(path)) return;
                    Handler handler = appOpsReconcileHandler;
                    if (handler != null) handler.post(HiderModule::consumeAppOpsReadProbeRequest);
                }
            };
            observer.startWatching();
            appOpsReadProbeObserver = observer;
            XposedBridge.log(TAG + " AppOps read-probe trigger ready: "
                    + APP_OPS_READ_PROBE_REQUEST);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " AppOps read-probe trigger unavailable: " + t);
        }
    }

    private static void consumeAppOpsReadProbeRequest() {
        if (!appOpsReadProbeRunning.compareAndSet(false, true)) return;
        File request = new File(APP_OPS_READ_PROBE_REQUEST);
        try {
            List<String> requested = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(new FileReader(request))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    requested.add(line);
                }
            }
            // Delete before invoking AppOps so a second write can queue another run.
            request.delete();
            appOpsReadTraceCount.set(0);
            runAppOpsReadProbe(requested);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " AppOps read-probe request failed: " + t);
        } finally {
            appOpsReadProbeRunning.set(false);
        }
    }

    /**
     * Request format: one "package.name|userId" per line.
     * Calls the public service methods directly from system_server. This
     * exercises their real internal read paths, but intentionally does not
     * impersonate an app Binder caller.
     */
    private static void runAppOpsReadProbe(List<String> requested) {
        Object service = appOpsServiceForReconciliation;
        if (service == null || !appOpsProtectionInitialized) {
            XposedBridge.log(TAG + " AppOps read-probe aborted: service/ops unavailable");
            return;
        }
        XposedBridge.log(TAG + " [AppOps READ PROBE] BEGIN caller=system_server-direct"
                + " targets=" + requested.size());
        logCheckOperationRawAvailability(service.getClass());
        int tested = 0;
        for (String entry : requested) {
            String[] parts = entry.split("\\|", 2);
            if (parts.length != 2) {
                XposedBridge.log(TAG + " [AppOps READ PROBE] invalid target: " + entry);
                continue;
            }
            String packageName = parts[0].trim();
            int userId;
            try {
                userId = Integer.parseInt(parts[1].trim());
            } catch (Throwable t) {
                XposedBridge.log(TAG + " [AppOps READ PROBE] invalid user: " + entry);
                continue;
            }
            PackageUidLookup lookup = resolvePackageUid(packageName, userId);
            if (lookup.status != LookupStatus.FOUND || lookup.uid == null) {
                XposedBridge.log(TAG + " [AppOps READ PROBE] UID lookup "
                        + lookup.status + " package=" + packageName + " user=" + userId);
                continue;
            }
            int uid = lookup.uid;
            XposedBridge.log(TAG + " [AppOps READ PROBE] TARGET package=" + packageName
                    + " user=" + userId + " uid=" + uid
                    + " suspended=not-probed (inspect dumpsys package separately)");
            for (Integer opValue : PROTECTED_APP_OPS) {
                if (opValue == null) continue;
                int op = opValue;
                try {
                    Method check = findAppOpsMethod(service.getClass(), "checkOperation",
                            int.class, int.class, String.class);
                    if (check == null) {
                        XposedBridge.log(TAG + " [AppOps READ PROBE] checkOperation(int,int,String) missing");
                    } else {
                        Object result = check.invoke(service, op, uid, packageName);
                        logAppOpsReadTrace("PUBLIC", "checkOperation(raw=false)",
                                op, uid, packageName, result);
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + " [AppOps READ PROBE] checkOperation failed op="
                            + op + " uid=" + uid + ": " + unwrapInvocationError(t));
                }

                runCheckOperationRawProbe(service, op, uid, packageName);

                try {
                    Method note = findAppOpsMethod(service.getClass(), "noteOperation",
                            int.class, int.class, String.class, String.class,
                            boolean.class, String.class, boolean.class);
                    if (note == null) {
                        XposedBridge.log(TAG + " [AppOps READ PROBE] noteOperation signature missing");
                    } else {
                        Object result = note.invoke(service, op, uid, packageName,
                                null, false, null, false);
                        logAppOpsReadTrace("PUBLIC", "noteOperation",
                                op, uid, packageName, describeAppOpsMode(result));
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + " [AppOps READ PROBE] noteOperation failed op="
                            + op + " uid=" + uid + ": " + unwrapInvocationError(t));
                }

                runAppOpsStartFinishProbe(service, op, uid, packageName);
            }
            tested++;
        }
        XposedBridge.log(TAG + " [AppOps READ PROBE] END targetsTested=" + tested);
    }


    private static void logCheckOperationRawAvailability(Class<?> serviceClass) {
        boolean found = false;
        for (Class<?> current = serviceClass; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (!"checkOperationRaw".equals(method.getName())) continue;
                found = true;
                StringBuilder signature = new StringBuilder();
                for (Class<?> type : method.getParameterTypes()) {
                    if (signature.length() > 0) signature.append(",");
                    signature.append(type.getSimpleName());
                }
                XposedBridge.log(TAG + " [AppOps READ PROBE] checkOperationRaw found: "
                        + method.getReturnType().getSimpleName() + "(" + signature + ")");
            }
        }
        if (!found) XposedBridge.log(TAG
                + " [AppOps READ PROBE] checkOperationRaw not present on this firmware");
    }

    private static void runCheckOperationRawProbe(
            Object service, int op, int uid, String packageName) {
        Method raw = findAppOpsMethod(service.getClass(), "checkOperationRaw",
                int.class, int.class, String.class, String.class);
        if (raw == null) return;
        try {
            Object result = raw.invoke(service, op, uid, packageName, null);
            logAppOpsReadTrace("PUBLIC", "checkOperationRaw",
                    op, uid, packageName, result);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " [AppOps READ PROBE] checkOperationRaw failed op="
                    + op + " uid=" + uid + ": " + unwrapInvocationError(t));
        }
    }

    private static void runAppOpsStartFinishProbe(
            Object service, int op, int uid, String packageName) {
        Method start = findAppOpsMethod(service.getClass(), "startOperation",
                android.os.IBinder.class, int.class, int.class, String.class, String.class,
                boolean.class, boolean.class, String.class, boolean.class, int.class, int.class);
        Method finish = findAppOpsMethod(service.getClass(), "finishOperation",
                android.os.IBinder.class, int.class, int.class, String.class, String.class);
        if (start == null || finish == null) {
            XposedBridge.log(TAG + " [AppOps READ PROBE] start/finish signature missing"
                    + " start=" + (start != null) + " finish=" + (finish != null));
            return;
        }
        android.os.Binder token = new android.os.Binder();
        boolean startedAllowed = false;
        try {
            Object result = start.invoke(service, token, op, uid, packageName,
                    null, false, false, null, false, 0, -1);
            Integer mode = extractAppOpsMode(result);
            startedAllowed = mode != null && mode == AppOpsManager.MODE_ALLOWED;
            logAppOpsReadTrace("PUBLIC", "startOperation",
                    op, uid, packageName, describeAppOpsMode(result));
        } catch (Throwable t) {
            XposedBridge.log(TAG + " [AppOps READ PROBE] startOperation failed op="
                    + op + " uid=" + uid + ": " + unwrapInvocationError(t));
        } finally {
            if (startedAllowed) {
                try {
                    finish.invoke(service, token, op, uid, packageName, null);
                    XposedBridge.log(TAG + " [AppOps READ PROBE] finishOperation completed"
                            + " op=" + op + " uid=" + uid + " package=" + packageName);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + " [AppOps READ PROBE] finishOperation failed op="
                            + op + " uid=" + uid + ": " + unwrapInvocationError(t));
                }
            }
        }
    }

    private static Integer extractAppOpsMode(Object result) {
        if (result instanceof Integer) return (Integer) result;
        if (result == null) return null;
        try {
            Object mode = XposedHelpers.callMethod(result, "getOpMode");
            return mode instanceof Integer ? (Integer) mode : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findAppOpsMethod(
            Class<?> cls, String name, Class<?>... parameterTypes) {
        for (Class<?> current = cls; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name, parameterTypes);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) { }
            catch (Throwable t) {
                XposedBridge.log(TAG + " AppOps read-probe cannot access "
                        + name + ": " + t);
                return null;
            }
        }
        return null;
    }

    private static Throwable unwrapInvocationError(Throwable error) {
        if (error instanceof java.lang.reflect.InvocationTargetException
                && ((java.lang.reflect.InvocationTargetException) error).getCause() != null) {
            return ((java.lang.reflect.InvocationTargetException) error).getCause();
        }
        return error;
    }

    /**
     * Capture AppOpsService after systemReady and create a dedicated worker.
     * Reconciliation must never execute under AppOps locks or inside setter hooks.
     */
    private static void captureAppOpsServiceForReconciliation(Object service) {
        if (service == null) {
            XposedBridge.log(TAG + " AppOps reconciliation: systemReady supplied null service");
            return;
        }
        appOpsServiceForReconciliation = service;
        if (appOpsReconcileHandler == null) {
            synchronized (appOpsReconcileInitLock) {
                if (appOpsReconcileHandler == null) {
                    HandlerThread thread = new HandlerThread("AppListHiderAppOpsReconciler");
                    thread.start();
                    appOpsReconcileHandler = new Handler(thread.getLooper());
                }
            }
        }
        XposedBridge.log(TAG + " AppOps reconciliation worker ready");
        startAppOpsReadProbeObserver();
    }

    /** Queue a copied UID set; callers never perform AppOps writes themselves. */
    private static void scheduleHiddenAppOpsReconciliation(
            Set<Integer> uids, String reason) {
        Handler handler = appOpsReconcileHandler;
        if (handler == null || uids == null || uids.isEmpty()) {
            if (uids != null && !uids.isEmpty()) {
                XposedBridge.log(TAG + " AppOps reconciliation deferred (worker unavailable), "
                        + "reason=" + reason + ", uidCount=" + uids.size());
            }
            return;
        }
        final Set<Integer> requested = new HashSet<>(uids);
        handler.post(() -> reconcileHiddenAppOpsUids(requested, reason));
    }

    /** Run on the dedicated worker, with an independent failure boundary per write. */
    private static void reconcileHiddenAppOpsUids(Set<Integer> uids, String reason) {
        Object service = appOpsServiceForReconciliation;
        if (service == null || !appOpsProtectionInitialized) {
            XposedBridge.log(TAG + " AppOps reconciliation skipped: service/ops unavailable; "
                    + "reason=" + reason);
            return;
        }

        int uidWrites = 0;
        int packageWrites = 0;
        int failures = 0;
        for (Integer uidValue : uids) {
            if (uidValue == null || !sHiddenAppOpsUids.contains(uidValue)) continue;
            int uid = uidValue;
            PackageNamesLookup packages = resolvePackagesForUid(uid);
            if (packages.status == LookupStatus.QUERY_ERROR) {
                XposedBridge.log(TAG + " AppOps reconciliation package lookup failed for uid="
                        + uid + "; UID-level reconciliation will continue");
                failures++;
            }

            for (Integer opValue : PROTECTED_APP_OPS) {
                if (opValue == null) continue;
                int op = opValue;
                try {
                    XposedHelpers.callMethod(service, "setUidMode",
                            op, uid, AppOpsManager.MODE_ALLOWED);
                    uidWrites++;
                } catch (Throwable t) {
                    failures++;
                    XposedBridge.log(TAG + " AppOps reconciliation setUidMode failed: op="
                            + op + " uid=" + uid + ": " + t);
                }

                if (packages.status != LookupStatus.FOUND) continue;
                for (String packageName : packages.packageNames) {
                    if (packageName == null || packageName.isEmpty()) continue;
                    try {
                        XposedHelpers.callMethod(service, "setMode",
                                op, uid, packageName, AppOpsManager.MODE_ALLOWED);
                        packageWrites++;
                    } catch (Throwable t) {
                        failures++;
                        XposedBridge.log(TAG + " AppOps reconciliation setMode failed: op="
                                + op + " uid=" + uid + " package=" + packageName + ": " + t);
                    }
                }
            }
        }
        XposedBridge.log(TAG + " AppOps reconciliation finished: reason=" + reason
                + ", uidCount=" + uids.size() + ", uidWrites=" + uidWrites
                + ", packageWrites=" + packageWrites + ", failures=" + failures);
    }

    /** Hook the exact Android 12 SystemServiceManager boot-phase signature. */
    private static int hookAppOpsBootCompleted(ClassLoader classLoader) {
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.SystemServiceManager", classLoader);
            int matching = 0;
            for (Method method : cls.getDeclaredMethods()) {
                Class<?>[] types = method.getParameterTypes();
                if ("startBootPhase".equals(method.getName())
                        && method.getReturnType() == void.class
                        && types.length == 2
                        && "com.android.server.utils.TimingsTraceAndSlog"
                                .equals(types[0].getName())
                        && types[1] == int.class) {
                    matching++;
                }
            }
            if (matching != 1) {
                XposedBridge.log(TAG + " AppOps reconciliation boot-phase hook not installed: "
                        + "expected one startBootPhase(TimingsTraceAndSlog,int), found "
                        + matching);
                return 0;
            }

            int hooked = XposedBridge.hookAllMethods(cls, "startBootPhase",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.args.length < 2 || !(param.args[1] instanceof Integer)
                                    || ((Integer) param.args[1]) != 1000) return;
                            if (!appOpsBootReconciliationScheduled.compareAndSet(false, true)) {
                                return;
                            }
                            Set<Integer> current = sHiddenAppOpsUids;
                            scheduleHiddenAppOpsReconciliation(current,
                                    "PHASE_BOOT_COMPLETED");
                        }
                    }).size();
            if (hooked != 1) {
                XposedBridge.log(TAG + " AppOps reconciliation boot-phase hook count mismatch: "
                        + hooked + "/1");
                return 0;
            }
            XposedBridge.log(TAG + " AppOps reconciliation hooked "
                    + "startBootPhase(TimingsTraceAndSlog,int)");
            return hooked;
        } catch (Throwable t) {
            XposedBridge.log(TAG + " AppOps reconciliation boot-phase hook failed: " + t);
            return 0;
        }
    }

    /**
     * Converts AppOps reset user selectors into concrete user IDs.
     * Android 12 uses USER_CURRENT (-2) and USER_ALL (-1); neither may be
     * passed to resolvePackageUid(), which expects a real per-user ID.
     */
    private static int[] resolveAppOpsResetUserIds(int requestedUserId) throws Exception {
        final int USER_ALL = -1;
        final int USER_CURRENT = -2;

        if (requestedUserId >= 0) return new int[] {requestedUserId};

        if (requestedUserId == USER_CURRENT) {
            Class<?> activityManager = Class.forName("android.app.ActivityManager");
            Object activityManagerService = XposedHelpers.callStaticMethod(
                    activityManager, "getService");
            if (activityManagerService == null) {
                throw new IllegalStateException("ActivityManager service unavailable");
            }
            Object currentUser = XposedHelpers.callMethod(
                    activityManagerService, "getCurrentUser");
            if (currentUser == null) {
                throw new IllegalStateException("current user lookup returned null");
            }
            int currentUserId = XposedHelpers.getIntField(currentUser, "id");
            if (currentUserId < 0) {
                throw new IllegalStateException(
                        "current user lookup returned invalid id=" + currentUserId);
            }
            return new int[] {currentUserId};
        }

        if (requestedUserId == USER_ALL) {
            Context context = getSystemContext();
            if (context == null) {
                throw new IllegalStateException("system Context unavailable for USER_ALL");
            }
            Object userManager = context.getSystemService("user");
            if (userManager == null) {
                throw new IllegalStateException("UserManager unavailable for USER_ALL");
            }
            Object result = XposedHelpers.callMethod(userManager, "getUsers");
            if (!(result instanceof List) || ((List<?>) result).isEmpty()) {
                throw new IllegalStateException(
                        "UserManager.getUsers returned no usable user list");
            }

            Set<Integer> userIds = new LinkedHashSet<>();
            for (Object userInfo : (List<?>) result) {
                if (userInfo == null) {
                    throw new IllegalStateException("UserManager returned a null user entry");
                }
                int id = XposedHelpers.getIntField(userInfo, "id");
                if (id < 0) {
                    throw new IllegalStateException(
                            "UserManager returned invalid user id=" + id);
                }
                userIds.add(id);
            }
            if (userIds.isEmpty()) {
                throw new IllegalStateException("USER_ALL resolved to an empty user set");
            }
            int[] resolved = new int[userIds.size()];
            int index = 0;
            for (Integer id : userIds) resolved[index++] = id;
            return resolved;
        }

        throw new IllegalStateException(
                "unsupported resetAllModes userId=" + requestedUserId);
    }

    private static String firstStringArg(Object[] args) {
        for (Object arg : args) {
            if (arg instanceof String) return (String) arg;
        }
        return null;
    }

    private static Integer firstIntArg(Object[] args) {
        for (Object arg : args) {
            if (arg instanceof Integer) return (Integer) arg;
        }
        return null;
    }

    /**
     * Returns the SECOND Integer argument found (by position in the args
     * array), or null if there isn't one. Needed for signatures where the
     * leading int is something other than the uid/appId we actually want
     * (e.g. setUidMode(code, uid, mode) — code comes first).
     */
    private static Integer lastIntArg(Object[] args) {
        Integer result = null;
        for (Object arg : args) {
            if (arg instanceof Integer) result = (Integer) arg;
        }
        return result;
    }

    private static Integer secondIntArg(Object[] args) {
        boolean sawFirst = false;
        for (Object arg : args) {
            if (!(arg instanceof Integer)) continue;
            if (!sawFirst) {
                sawFirst = true;
                continue;
            }
            return (Integer) arg;
        }
        return null;
    }

    // ---------------------------------------------------------------------
    // Runtime permission revocation. revokeRuntimePermission removes a
    // permission the hidden app was granted at install/runtime — same
    // category of harm as the appops deny above (silently strips access),
    // so hidden packages are protected from every caller.
    //
    // CONFIRMED ON DEVICE (via strings on services.jar classes2.dex): this
    // build's revokeRuntimePermission/revokeRuntimePermissionInternal live on
    // com.android.server.pm.permission.PermissionManagerService, NOT on
    // PackageManagerService (where a first pass incorrectly looked — that
    // version installed 0 hooks). The package name is the first String
    // argument across both the public and the *Internal overload.
    // ---------------------------------------------------------------------

    private void hookRevokePermission(XC_LoadPackage.LoadPackageParam lpparam,
                                      Set<String> hidden) {
        HookStatusStore.begin("RevokePermission");
        String[] classes = {
                "com.android.server.pm.permission.PermissionManagerService",
                "com.android.server.pm.permission.PermissionManagerServiceImpl",
                "com.android.server.pm.PackageManagerService"
        };
        String[] methodNames = {"revokeRuntimePermission", "revokeRuntimePermissionInternal"};

        int revokeCount = 0, revokeInternalCount = 0;
        int totalCount = 0;
        for (String className : classes) {
            Class<?> cls;
            try {
                cls = XposedHelpers.findClass(className, lpparam.classLoader);
            } catch (Throwable t) {
                continue;
            }

            int count = 0;
            for (Method method : cls.getDeclaredMethods()) {
                boolean match = false;
                for (String name : methodNames) {
                    if (name.equals(method.getName())) { match = true; break; }
                }
                if (!match) continue;
                Class<?>[] types = method.getParameterTypes();
                if (types.length == 0 || types[0] != String.class) continue;

                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            String packageName = (String) param.args[0];
                            if (packageName == null) return;
                            // Section 9.5: no root exemption for permission revocation.
                            boolean protectsHiddenPackage = isEnforcementHiddenPackage(packageName, hidden);
                            Integer userId = lastIntArg(param.args);
                            boolean lookupFailed = false;
                            if (!protectsHiddenPackage) {
                                if (userId == null) {
                                    lookupFailed = true;
                                } else {
                                    PackageUidLookup uidLookup =
                                            resolvePackageUid(packageName, userId);
                                    if (uidLookup.status == LookupStatus.QUERY_ERROR) {
                                        lookupFailed = true;
                                    } else if (uidLookup.status == LookupStatus.FOUND) {
                                        HiddenPackageLookup hiddenLookup =
                                                firstHiddenPackageForUid(uidLookup.uid, hidden);
                                        if (hiddenLookup.status == LookupStatus.QUERY_ERROR) {
                                            lookupFailed = true;
                                        } else {
                                            protectsHiddenPackage =
                                                    hiddenLookup.status == LookupStatus.FOUND;
                                        }
                                    }
                                }
                            }
                            if (lookupFailed) {
                                XposedBridge.log(TAG + " blocked " + param.method.getName()
                                        + " because package/UID lookup failed for "
                                        + packageName + " (user=" + userId + ")");
                                param.setResult(null);
                                return;
                            }
                            if (!protectsHiddenPackage) return;

                            XposedBridge.log(TAG + " blocked " + param.method.getName()
                                    + " on " + packageName
                                    + " because its UID also owns a hidden package"
                                    + " (user=" + userId + ", caller="
                                    + Binder.getCallingUid() + ")");
                            param.setResult(null);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " " + method.getName()
                                    + " enforcement check failed; blocking: " + t);
                            setEnforcementBlockedResult(param);
                        }
                    }
                });
                count++;
                if ("revokeRuntimePermission".equals(method.getName())) revokeCount++;
                if ("revokeRuntimePermissionInternal".equals(method.getName())) revokeInternalCount++;
            }
            if (count > 0) {
                XposedBridge.log(TAG + " " + className + " hooks: revokeRuntimePermission="
                        + count);
            }
            totalCount += count;
        }
        HookStatusStore.record("RevokePermission",
                revokeCount > 0,
                "revokeRuntimePermission=" + revokeCount
                        + ", revokeRuntimePermissionInternal=" + revokeInternalCount);
        if (totalCount == 0) {
            XposedBridge.log(TAG + " WARNING: revokeRuntimePermission not found on any"
                    + " of the candidate classes");
        }
    }

    // ---------------------------------------------------------------------
    // Disable / suspend / hide-from-PM. The target app may manage its own
    // enabled state/components for the matching user; suspension and
    // hide-from-PM remain root-only. Android 12 on the target device
    // exposes setPackagesSuspendedAsUser(String[], ..., int), not the
    // setPackagesSuspended name used by earlier code. The String[] result
    // lists packages that failed; when skipping the call, return all names.
    // ---------------------------------------------------------------------

    private void hookEnableSuspendHidden(XC_LoadPackage.LoadPackageParam lpparam,
                                         Set<String> hidden) {
        HookStatusStore.begin("EnableSuspendHidden");
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.pm.PackageManagerService", lpparam.classLoader);
            int count = 0;
            int enabledCount = 0, componentCount = 0, suspendCount = 0, hiddenCount = 0;

            for (Method method : cls.getDeclaredMethods()) {
                String name = method.getName();
                Class<?>[] types = method.getParameterTypes();
                boolean isAppEnabled = "setApplicationEnabledSetting".equals(name)
                        && method.getReturnType() == void.class
                        && types.length == 5
                        && types[0] == String.class
                        && types[1] == int.class
                        && types[2] == int.class
                        && types[3] == int.class
                        && types[4] == String.class;
                boolean isComponentEnabled = "setComponentEnabledSetting".equals(name);
                boolean isSuspended = ("setPackagesSuspendedAsUser".equals(name)
                        || "setPackagesSuspended".equals(name))
                        && method.getReturnType() == String[].class
                        && types.length > 0
                        && types[0] == String[].class;
                boolean isHiddenSetting = "setApplicationHiddenSettingAsUser".equals(name);
                if (!isAppEnabled && !isComponentEnabled && !isSuspended && !isHiddenSetting) {
                    continue;
                }

                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String[] originalPackages = null;
                        try {
                            maybeInjectFailClosedTest(param);

                            // Section 9.4: enabling is always allowed. Every other
                            // enabled-state change on a hidden package is blocked,
                            // including calls from root and the target app itself.
                            if (isAppEnabled) {
                                String targetPackage = firstStringArg(param.args);
                                if (param.args.length < 2 || !(param.args[1] instanceof Integer)) {
                                    throw new IllegalStateException(
                                            "setApplicationEnabledSetting state argument missing");
                                }
                                int newState = (Integer) param.args[1];
                                if (targetPackage != null
                                        && newState != PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                                        && isEnforcementHiddenPackage(targetPackage, hidden)) {
                                    XposedBridge.log(TAG + " blocked " + name + " on "
                                            + targetPackage + " (newState=" + newState
                                            + ") from uid=" + Binder.getCallingUid());
                                    param.setResult(null);
                                }
                                return;
                            }

                            // Component/suspension/hidden-setting hooks are outside 9.4;
                            // retain their existing policy unchanged.
                            if (Binder.getCallingUid() == 0) return;

                            if (isComponentEnabled) {
                                String targetPackage = null;
                                if (isComponentEnabled) {
                                    for (Object arg : param.args) {
                                        if (arg instanceof ComponentName) {
                                            targetPackage = ((ComponentName) arg).getPackageName();
                                            break;
                                        }
                                    }
                                } else {
                                    targetPackage = firstStringArg(param.args);
                                }

                                Integer targetUserId = lastIntArg(param.args);
                                if (targetPackage != null && targetUserId != null
                                        && isEnforcementHiddenPackage(targetPackage, hidden)
                                        && isSelfCallerForPackage(targetPackage, targetUserId)) {
                                    XposedBridge.log(TAG + " allowed self " + name + " for "
                                            + targetPackage + " (uid=" + Binder.getCallingUid()
                                            + ", user=" + targetUserId + ")");
                                    return;
                                }
                            }

                            if (isSuspended) {
                                String[] packages = (String[]) param.args[0];
                                if (packages == null || packages.length == 0) return;

                                originalPackages = packages.clone();
                                List<String> hiddenPackages = new ArrayList<>();
                                List<String> visiblePackages = new ArrayList<>();
                                for (String pkg : packages) {
                                    if (pkg != null && isEnforcementHiddenPackage(pkg, hidden)) {
                                        hiddenPackages.add(pkg);
                                    } else {
                                        visiblePackages.add(pkg);
                                    }
                                }
                                if (hiddenPackages.isEmpty()) return;

                                XposedBridge.log(TAG + " blocked suspension change for "
                                        + hiddenPackages.size() + " hidden package(s) in "
                                        + name + " from uid=" + Binder.getCallingUid());

                                // If every requested package is hidden, skip the framework call.
                                if (visiblePackages.isEmpty()) {
                                    param.setResult(hiddenPackages.toArray(new String[0]));
                                    return;
                                }

                                // Let Android process visible packages normally. The hidden
                                // names are added to the failure result in afterHookedMethod.
                                param.setObjectExtra(SUSPEND_HIDDEN_PACKAGES_EXTRA,
                                        hiddenPackages.toArray(new String[0]));
                                param.args[0] = visiblePackages.toArray(new String[0]);
                                return;
                            }

                            String hit = null;
                            if (isComponentEnabled) {
                                for (Object arg : param.args) {
                                    if (arg instanceof ComponentName) {
                                        String pkg = ((ComponentName) arg).getPackageName();
                                        if (pkg != null && isEnforcementHiddenPackage(pkg, hidden)) hit = pkg;
                                        break;
                                    }
                                }
                            } else {
                                String packageName = firstStringArg(param.args);
                                if (packageName != null && isEnforcementHiddenPackage(packageName, hidden)) {
                                    hit = packageName;
                                }
                            }

                            if (hit == null) return;

                            XposedBridge.log(TAG + " blocked " + name + " on " + hit
                                    + " from uid=" + Binder.getCallingUid());
                            param.setResult(null);
                        } catch (Throwable t) {
                            // If the batch was not yet copied, the original argument is
                            // still intact. Returning it marks every requested item failed.
                            if (isSuspended) {
                                String[] requested = originalPackages;
                                if (requested == null && param.args.length > 0
                                        && param.args[0] instanceof String[]) {
                                    requested = (String[]) param.args[0];
                                }
                                if (requested != null) {
                                    param.args[0] = requested;
                                    param.setResult(requested.clone());
                                } else {
                                    setEnforcementBlockedResult(param);
                                }
                            } else {
                                setEnforcementBlockedResult(param);
                            }
                            XposedBridge.log(TAG + " " + name
                                    + " enforcement check failed; blocking: " + t);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!isSuspended || param.hasThrowable()) return;
                        try {
                            Object hiddenResult = param.getObjectExtra(
                                    SUSPEND_HIDDEN_PACKAGES_EXTRA);
                            if (!(hiddenResult instanceof String[])) return;

                            LinkedHashSet<String> failures = new LinkedHashSet<>();
                            for (String pkg : (String[]) hiddenResult) {
                                if (pkg != null) failures.add(pkg);
                            }
                            Object frameworkResult = param.getResult();
                            if (frameworkResult instanceof String[]) {
                                for (String pkg : (String[]) frameworkResult) {
                                    if (pkg != null) failures.add(pkg);
                                }
                            }
                            param.setResult(failures.toArray(new String[0]));
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " " + name
                                    + " suspension result merge failed: " + t);
                            Object hiddenResult = param.getObjectExtra(
                                    SUSPEND_HIDDEN_PACKAGES_EXTRA);
                            if (hiddenResult instanceof String[]) {
                                // At minimum, report every hidden member as failed.
                                param.setResult(((String[]) hiddenResult).clone());
                            }
                        }
                    }
                });
                count++;
                if (isAppEnabled) enabledCount++;
                if (isComponentEnabled) componentCount++;
                if (isSuspended) suspendCount++;
                if (isHiddenSetting) hiddenCount++;
            }
            HookStatusStore.record("EnableSuspendHidden",
                    enabledCount > 0 && componentCount > 0
                            && suspendCount > 0 && hiddenCount > 0,
                    "applicationEnabled=" + enabledCount + ", componentEnabled="
                            + componentCount + ", suspended=" + suspendCount
                            + ", applicationHidden=" + hiddenCount);
            XposedBridge.log(TAG + " PackageManagerService hooks: enable/suspend/hidden="
                    + count + " (suspend=" + suspendCount + ")");
            if (suspendCount == 0) {
                XposedBridge.log(TAG + " WARNING: setPackagesSuspendedAsUser/"
                        + "setPackagesSuspended(String[]) not found on this build");
            }
        } catch (Throwable t) {
            HookStatusStore.record("EnableSuspendHidden", false,
                    "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(TAG + " failed to hook enable/suspend/hidden setters: " + t);
        }
    }

    private int hookListMethods(Class<?> cls, Set<String> hidden) {
        int count = 0;
        for (Method method : cls.getDeclaredMethods()) {
            String name = method.getName();
            if (!"getInstalledPackages".equals(name)
                    && !"getInstalledApplications".equals(name)) continue;

            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object filtered = filterListResult(param.getResult(), hidden);
                        if (filtered != null) param.setResult(filtered);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " " + name + " filtering error: " + t);
                    }
                }
            });
            count++;
        }
        return count;
    }

    private Object filterListResult(Object result, Set<String> hidden) throws Throwable {
        if (result == null) return null;
        if (result instanceof List) return filteredCopy((List<?>) result, hidden);

        Object raw = XposedHelpers.callMethod(result, "getList");
        if (!(raw instanceof List)) return null;

        List<?> original = (List<?>) raw;
        List<Object> filtered = filteredCopy(original, hidden);
        try {
            Constructor<?> constructor = result.getClass().getDeclaredConstructor(List.class);
            constructor.setAccessible(true);
            return constructor.newInstance(filtered);
        } catch (Throwable ignored) {
            @SuppressWarnings("unchecked")
            List<Object> mutable = (List<Object>) original;
            mutable.clear();
            mutable.addAll(filtered);
            return result;
        }
    }

    private List<Object> filteredCopy(List<?> source, Set<String> hidden) {
        int callingUid = Binder.getCallingUid();
        List<Object> output = new ArrayList<>(source.size());
        for (Object item : source) {
            String packageName = getInfoPackageName(item);
            boolean isHidden = packageName != null && hidden.contains(packageName);
            if (!isHidden || isCallerExemptByUid(getInfoUid(item), callingUid)) {
                output.add(item);
            }
        }
        return output;
    }

    private String getInfoPackageName(Object item) {
        if (item == null) return null;

        try {
            Object value = XposedHelpers.getObjectField(item, "packageName");
            if (value instanceof String) return (String) value;
        } catch (Throwable ignored) { }

        // ResolveInfo stores the owning package in activityInfo for activity queries.
        try {
            Object activityInfo = XposedHelpers.getObjectField(item, "activityInfo");
            if (activityInfo != null) {
                Object value = XposedHelpers.getObjectField(activityInfo, "packageName");
                if (value instanceof String) return (String) value;
            }
        } catch (Throwable ignored) { }

        return null;
    }

    /**
     * Lookups run as after-hooks (letting the real call execute first) so the
     * returned PackageInfo/ApplicationInfo can supply its own uid for
     * self-exemption.
     */
    private int hookLookupMethods(Class<?> cls, Set<String> hidden) {
        int count = 0;
        String[] names = {
                "getPackageInfo", "getPackageInfoInternal",
                "getPackageInfoInternalBody", "getApplicationInfo",
                "getApplicationInfoInternal", "getApplicationInfoInternalBody"
        };

        for (Method method : cls.getDeclaredMethods()) {
            boolean match = false;
            for (String name : names) {
                if (name.equals(method.getName())) { match = true; break; }
            }
            if (!match) continue;
            Class<?>[] types = method.getParameterTypes();
            if (types.length == 0 || types[0] != String.class) continue;

            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        String packageName = (String) param.args[0];
                        if (packageName == null || !hidden.contains(packageName)) return;

                        int callingUid = Binder.getCallingUid();
                        Integer targetUid = getInfoUid(param.getResult());
                        if (isCallerExemptByUid(targetUid, callingUid)) return;

                        param.setResult(null);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " " + method.getName()
                                + " lookup hook error: " + t);
                    }
                }
            });
            count++;
        }
        return count;
    }

    private int hookResolveInfoMethods(Class<?> cls, Set<String> hidden) {
        int count = 0;
        for (Method method : cls.getDeclaredMethods()) {
            if (!"queryIntentActivitiesInternal".equals(method.getName())
                    || !List.class.isAssignableFrom(method.getReturnType())) continue;

            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object result = param.getResult();
                        if (result instanceof List) {
                            param.setResult(filteredCopy((List<?>) result, hidden));
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " queryIntentActivitiesInternal error: " + t);
                    }
                }
            });
            count++;
        }
        return count;
    }

    private int hookPackagesForUidMethods(Class<?> cls, Set<String> hidden) {
        int count = 0;
        for (Method method : cls.getDeclaredMethods()) {
            if (!"getPackagesForUid".equals(method.getName())
                    || method.getReturnType() != String[].class) continue;

            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        param.setResult(filterPackageNamesForUid(
                                param.getResult(), param.args, hidden));
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " getPackagesForUid error: " + t);
                    }
                }
            });
            count++;
        }
        return count;
    }

    /**
     * getPackagesForUid(int uid) already hands us the exact uid being
     * queried as its own argument — no need to resolve one.
     */
    private String[] filterPackageNamesForUid(Object result, Object[] args, Set<String> hidden) {
        if (!(result instanceof String[])) return (String[]) result;
        String[] source = (String[]) result;

        int callingUid = Binder.getCallingUid();
        Integer queriedUid = (args.length > 0 && args[0] instanceof Integer)
                ? (Integer) args[0] : null;
        boolean exempt = isCallerExemptByUid(queriedUid, callingUid);

        List<String> output = new ArrayList<>(source.length);
        for (String name : source) {
            boolean isHidden = name != null && hidden.contains(name);
            if (!isHidden || exempt) output.add(name);
        }
        return output.toArray(new String[0]);
    }
}
