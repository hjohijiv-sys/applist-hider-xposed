package com.personal.applisthider;

import static com.personal.applisthider.HiderModule.TAG;
import static com.personal.applisthider.HiderModule.isEnforcementHiddenPackage;
import static com.personal.applisthider.HiderModule.notifyClearUserDataFailure;
import static com.personal.applisthider.HiderModule.setEnforcementBlockedResult;

import java.lang.reflect.Method;
import java.util.Set;

import android.os.Binder;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

final class ClearUserDataHook {
    private ClearUserDataHook() {}

        static void hookClearUserData(XC_LoadPackage.LoadPackageParam lpparam, Set<String> hidden) {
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
    
}
