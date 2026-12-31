package com.personal.applisthider;

import static com.personal.applisthider.HiderModule.TAG;
import static com.personal.applisthider.HiderModule.SHARED_UID_KILL_EXTRA;
import static com.personal.applisthider.HiderModule.PREVIOUS_KILL_DEPTH_EXTRA;
import static com.personal.applisthider.HiderModule.SHARED_UID_KILL_REGISTRATION_TEST_EXTRA;
import static com.personal.applisthider.HiderModule.inSharedUidKill;
import static com.personal.applisthider.HiderModule.firstHiddenPackageForKillUid;
import static com.personal.applisthider.HiderModule.isUnsupportedKillUidSignatureTestEnabled;
import static com.personal.applisthider.HiderModule.maybeInjectPermissionChangeKillFailClosedTest;
import static com.personal.applisthider.HiderModule.maybeInjectSharedUidKillRegistrationTest;
import static com.personal.applisthider.HiderModule.maybeInjectSharedUidKillCleanupTest;
import static com.personal.applisthider.HiderModule.restoreSharedUidKillDepth;
import static com.personal.applisthider.HiderModule.isSharedUidKillCleanupTestEnabled;
import static com.personal.applisthider.HiderModule.isSharedUidKillFollowupTestEnabled;
import static com.personal.applisthider.HiderModule.isSharedUidKillFilteringActive;
import static com.personal.applisthider.HiderModule.processContainsHiddenPackage;
import static com.personal.applisthider.HiderModule.isEnforcementHiddenPackage;
import static com.personal.applisthider.HiderModule.setEnforcementBlockedResult;

import android.os.Binder;

import java.lang.reflect.Method;
import java.util.Set;

import com.personal.applisthider.HiderModule.HiddenPackageLookup;
import com.personal.applisthider.HiderModule.LookupStatus;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

final class KillExtrasHook {
    private KillExtrasHook() {}


    static void hookKillExtras(XC_LoadPackage.LoadPackageParam lpparam, Set<String> hidden) {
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

    static void hookSharedUidKillProcessFiltering(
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
}
