package com.personal.applisthider;

import static com.personal.applisthider.CallerExemptions.isCallerExemptByUid;
import static com.personal.applisthider.ProcessNames.processName;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import android.content.ComponentName;
import android.content.Intent;
import android.os.Binder;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

final class ActivityTaskManagerHook {
    private static final String PARCELED_LIST_SLICE = "android.content.pm.ParceledListSlice";

    private ActivityTaskManagerHook() {}

    static void hookActivityTaskManagerService(XC_LoadPackage.LoadPackageParam lpparam,
                                                Set<String> hidden) {
        HookStatusStore.begin("ActivityTaskManagerService");
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.wm.ActivityTaskManagerService", lpparam.classLoader);
            int count = 0;
            for (Method method : cls.getDeclaredMethods()) {
                if (!"getRecentTasks".equals(method.getName())) continue;

                if (!PARCELED_LIST_SLICE.equals(method.getReturnType().getName())) {
                    XposedBridge.log(HiderModule.TAG + " ActivityTaskManagerService.getRecentTasks skipped"
                            + " (not a list overload): " + method);
                    continue;
                }

                XposedBridge.log(HiderModule.TAG + " ActivityTaskManagerService.getRecentTasks found: "
                        + method);

                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object filtered = filterRecentTasksResult(param.getResult(), hidden);
                            if (filtered != null) param.setResult(filtered);
                        } catch (Throwable t) {
                            XposedBridge.log(HiderModule.TAG + " getRecentTasks filtering error: " + t);
                        }
                    }
                });
                count++;
            }
            HookStatusStore.record("ActivityTaskManagerService", count > 0,
                    "getRecentTasks hooks=" + count);
            XposedBridge.log(HiderModule.TAG + " ActivityTaskManagerService hooks: getRecentTasks=" + count);
            if (count == 0) {
                XposedBridge.log(HiderModule.TAG + " WARNING: getRecentTasks (ParceledListSlice) not found");
            }
        } catch (Throwable t) {
            HookStatusStore.record("ActivityTaskManagerService", false,
                    "installation error: " + t.getClass().getSimpleName());
            XposedBridge.log(HiderModule.TAG + " failed to hook ActivityTaskManagerService: " + t);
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
    static Object filterRecentTasksResult(Object result, Set<String> hidden) throws Throwable {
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
        XposedBridge.log(HiderModule.TAG + " getRecentTasks: caller uid=" + callingUid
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
}
