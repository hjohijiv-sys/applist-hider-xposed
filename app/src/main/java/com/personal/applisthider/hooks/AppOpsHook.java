package com.personal.applisthider;

import static com.personal.applisthider.HiderModule.*;
import static com.personal.applisthider.ArgExtractors.firstIntArg;
import static com.personal.applisthider.ArgExtractors.firstStringArg;
import static com.personal.applisthider.ArgExtractors.secondIntArg;
import static com.personal.applisthider.UidResolution.resolvePackageUid;

import java.lang.reflect.Method;
import java.util.Set;

import android.app.AppOpsManager;
import android.os.Binder;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import com.personal.applisthider.HiderModule.AppOpsVerdict;
import com.personal.applisthider.HiderModule.HiddenPackageLookup;
import com.personal.applisthider.HiderModule.LookupStatus;
import com.personal.applisthider.HiderModule.PackageUidLookup;

final class AppOpsHook {
    private AppOpsHook() {}

    static void hookAppOps(XC_LoadPackage.LoadPackageParam lpparam, Set<String> hidden) {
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

    static int hookAppOpsReadDiagnostics(Class<?> cls) {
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

}
