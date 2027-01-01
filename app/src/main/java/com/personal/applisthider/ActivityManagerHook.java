package com.personal.applisthider;

import java.lang.reflect.Method;
import java.util.Set;

import android.os.Binder;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

final class ActivityManagerHook {
    private ActivityManagerHook() {}

    static void hookActivityManagerService(XC_LoadPackage.LoadPackageParam lpparam,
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

}
