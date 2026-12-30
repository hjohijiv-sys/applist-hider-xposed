package com.personal.applisthider;

import static com.personal.applisthider.ArgExtractors.lastIntArg;
import static com.personal.applisthider.HiderModule.TAG;
import static com.personal.applisthider.HiderModule.firstHiddenPackageForUid;
import static com.personal.applisthider.HiderModule.isEnforcementHiddenPackage;
import static com.personal.applisthider.HiderModule.setEnforcementBlockedResult;
import static com.personal.applisthider.UidResolution.resolvePackageUid;

import com.personal.applisthider.HiderModule.HiddenPackageLookup;
import com.personal.applisthider.HiderModule.LookupStatus;
import com.personal.applisthider.HiderModule.PackageUidLookup;

import java.lang.reflect.Method;
import java.util.Set;

import android.os.Binder;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

final class RevokePermissionHook {

    private RevokePermissionHook() {}

    static void hookRevokePermission(XC_LoadPackage.LoadPackageParam lpparam,
                                     Set<String> hidden) {
        HookStatusStore.begin("RevokePermission");
        String[] classes = {
                "com.android.server.pm.permission.PermissionManagerService",
                "com.android.server.pm.permission.PermissionManagerServiceImpl",
                "com.android.server.pm.PackageManagerService"
        };
        String[] methodNames = {"revokeRuntimePermission", "revokeRuntimePermissionInternal"};

        int revokeCount = 0, revokeInternalCount = 0;
        int totalCount = 0;
        for (String className : classes) {
            Class<?> cls;
            try {
                cls = XposedHelpers.findClass(className, lpparam.classLoader);
            } catch (Throwable t) {
                continue;
            }

            int count = 0;
            for (Method method : cls.getDeclaredMethods()) {
                boolean match = false;
                for (String name : methodNames) {
                    if (name.equals(method.getName())) { match = true; break; }
                }
                if (!match) continue;
                Class<?>[] types = method.getParameterTypes();
                if (types.length == 0 || types[0] != String.class) continue;

                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            String packageName = (String) param.args[0];
                            if (packageName == null) return;
                            // Section 9.5: no root exemption for permission revocation.
                            boolean protectsHiddenPackage = isEnforcementHiddenPackage(packageName, hidden);
                            Integer userId = lastIntArg(param.args);
                            boolean lookupFailed = false;
                            if (!protectsHiddenPackage) {
                                if (userId == null) {
                                    lookupFailed = true;
                                } else {
                                    PackageUidLookup uidLookup =
                                            resolvePackageUid(packageName, userId);
                                    if (uidLookup.status == LookupStatus.QUERY_ERROR) {
                                        lookupFailed = true;
                                    } else if (uidLookup.status == LookupStatus.FOUND) {
                                        HiddenPackageLookup hiddenLookup =
                                                firstHiddenPackageForUid(uidLookup.uid, hidden);
                                        if (hiddenLookup.status == LookupStatus.QUERY_ERROR) {
                                            lookupFailed = true;
                                        } else {
                                            protectsHiddenPackage =
                                                    hiddenLookup.status == LookupStatus.FOUND;
                                        }
                                    }
                                }
                            }
                            if (lookupFailed) {
                                XposedBridge.log(TAG + " blocked " + param.method.getName()
                                        + " because package/UID lookup failed for "
                                        + packageName + " (user=" + userId + ")");
                                param.setResult(null);
                                return;
                            }
                            if (!protectsHiddenPackage) return;

                            XposedBridge.log(TAG + " blocked " + param.method.getName()
                                    + " on " + packageName
                                    + " because its UID also owns a hidden package"
                                    + " (user=" + userId + ", caller="
                                    + Binder.getCallingUid() + ")");
                            param.setResult(null);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " " + method.getName()
                                    + " enforcement check failed; blocking: " + t);
                            setEnforcementBlockedResult(param);
                        }
                    }
                });
                count++;
                if ("revokeRuntimePermission".equals(method.getName())) revokeCount++;
                if ("revokeRuntimePermissionInternal".equals(method.getName())) revokeInternalCount++;
            }
            if (count > 0) {
                XposedBridge.log(TAG + " " + className + " hooks: revokeRuntimePermission="
                        + count);
            }
            totalCount += count;
        }
        HookStatusStore.record("RevokePermission",
                revokeCount > 0,
                "revokeRuntimePermission=" + revokeCount
                        + ", revokeRuntimePermissionInternal=" + revokeInternalCount);
        if (totalCount == 0) {
            XposedBridge.log(TAG + " WARNING: revokeRuntimePermission not found on any"
                    + " of the candidate classes");
        }
    
    }
}
