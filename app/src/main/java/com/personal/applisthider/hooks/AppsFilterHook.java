package com.personal.applisthider;

import static com.personal.applisthider.CallerExemptions.isCallerExemptByUid;
import static com.personal.applisthider.HiderModule.TAG;
import static com.personal.applisthider.HiderModule.PER_USER_RANGE;
import static com.personal.applisthider.HiderModule.loggedNullAppsFilterUid;
import static com.personal.applisthider.UidResolution.extractUid;

import java.lang.reflect.Method;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** AppsFilter visibility filtering hook. */
final class AppsFilterHook {
    private AppsFilterHook() { }

    static void hookAppsFilter(XC_LoadPackage.LoadPackageParam lpparam,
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

private static String extractPackageName(Object setting) {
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
}
