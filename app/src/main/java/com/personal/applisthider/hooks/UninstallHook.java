package com.personal.applisthider;

import static com.personal.applisthider.HiderModule.TAG;
import static com.personal.applisthider.HiderModule.extractUninstallPackageName;
import static com.personal.applisthider.HiderModule.isEnforcementHiddenPackage;
import static com.personal.applisthider.HiderModule.maybeInjectFailClosedTest;
import static com.personal.applisthider.HiderModule.notifyUninstallFailure;
import static com.personal.applisthider.HiderModule.setEnforcementBlockedResult;

import java.lang.reflect.Method;
import java.util.Set;

import android.os.Binder;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

final class UninstallHook {
    private UninstallHook() {}

    static void hookUninstall(XC_LoadPackage.LoadPackageParam lpparam, Set<String> hidden) {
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

}
