package com.personal.applisthider;

import static com.personal.applisthider.HiderModule.TAG;
import static com.personal.applisthider.HiderModule.runAppHibernationFailClosedSelfTestIfRequested;

import java.lang.reflect.Method;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

final class AppHibernationHook {
    private AppHibernationHook() { }

    static void hookAppHibernationService(XC_LoadPackage.LoadPackageParam lpparam,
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
}
