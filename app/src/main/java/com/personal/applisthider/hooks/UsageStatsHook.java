package com.personal.applisthider;

import static com.personal.applisthider.HiderModule.TAG;

import java.lang.reflect.Method;
import java.util.Set;

import android.os.Binder;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

final class UsageStatsHook {
    private UsageStatsHook() { }

static void hookUsageStatsService(XC_LoadPackage.LoadPackageParam lpparam,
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
}
