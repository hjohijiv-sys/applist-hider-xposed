package com.personal.applisthider;

import static com.personal.applisthider.HiderModule.TAG;
import static com.personal.applisthider.HiderModule.SUSPEND_HIDDEN_PACKAGES_EXTRA;
import static com.personal.applisthider.HiderModule.maybeInjectFailClosedTest;
import static com.personal.applisthider.HiderModule.isEnforcementHiddenPackage;
import static com.personal.applisthider.HiderModule.setEnforcementBlockedResult;
import static com.personal.applisthider.CallerExemptions.isSelfCallerForPackage;
import static com.personal.applisthider.ArgExtractors.firstStringArg;
import static com.personal.applisthider.ArgExtractors.lastIntArg;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.os.Binder;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

final class EnableSuspendHiddenHook {
    private EnableSuspendHiddenHook() {}

    static void hookEnableSuspendHidden(XC_LoadPackage.LoadPackageParam lpparam,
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
}
