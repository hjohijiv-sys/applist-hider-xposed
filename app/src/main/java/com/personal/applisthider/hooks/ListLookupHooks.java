package com.personal.applisthider;

import static com.personal.applisthider.HiderModule.TAG;
import static com.personal.applisthider.CallerExemptions.isCallerExemptByUid;
import static com.personal.applisthider.UidResolution.getInfoUid;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import android.os.Binder;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/** Package-list, package-lookup, ResolveInfo, and UID-package filtering hooks. */
final class ListLookupHooks {
    private ListLookupHooks() { }

    static int hookListMethods(Class<?> cls, Set<String> hidden) {
        int count = 0;
        for (Method method : cls.getDeclaredMethods()) {
            String name = method.getName();
            if (!"getInstalledPackages".equals(name)
                    && !"getInstalledApplications".equals(name)) continue;

            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object filtered = filterListResult(param.getResult(), hidden);
                        if (filtered != null) param.setResult(filtered);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " " + name + " filtering error: " + t);
                    }
                }
            });
            count++;
        }
        return count;
    }

    static Object filterListResult(Object result, Set<String> hidden) throws Throwable {
        if (result == null) return null;
        if (result instanceof List) return filteredCopy((List<?>) result, hidden);

        Object raw = XposedHelpers.callMethod(result, "getList");
        if (!(raw instanceof List)) return null;

        List<?> original = (List<?>) raw;
        List<Object> filtered = filteredCopy(original, hidden);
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

    static List<Object> filteredCopy(List<?> source, Set<String> hidden) {
        int callingUid = Binder.getCallingUid();
        List<Object> output = new ArrayList<>(source.size());
        for (Object item : source) {
            String packageName = getInfoPackageName(item);
            boolean isHidden = packageName != null && hidden.contains(packageName);
            if (!isHidden || isCallerExemptByUid(getInfoUid(item), callingUid)) {
                output.add(item);
            }
        }
        return output;
    }

    static String getInfoPackageName(Object item) {
        if (item == null) return null;

        try {
            Object value = XposedHelpers.getObjectField(item, "packageName");
            if (value instanceof String) return (String) value;
        } catch (Throwable ignored) { }

        // ResolveInfo stores the owning package in activityInfo for activity queries.
        try {
            Object activityInfo = XposedHelpers.getObjectField(item, "activityInfo");
            if (activityInfo != null) {
                Object value = XposedHelpers.getObjectField(activityInfo, "packageName");
                if (value instanceof String) return (String) value;
            }
        } catch (Throwable ignored) { }

        return null;
    }

    static int hookLookupMethods(Class<?> cls, Set<String> hidden) {
        int count = 0;
        String[] names = {
                "getPackageInfo", "getPackageInfoInternal",
                "getPackageInfoInternalBody", "getApplicationInfo",
                "getApplicationInfoInternal", "getApplicationInfoInternalBody"
        };

        for (Method method : cls.getDeclaredMethods()) {
            boolean match = false;
            for (String name : names) {
                if (name.equals(method.getName())) { match = true; break; }
            }
            if (!match) continue;
            Class<?>[] types = method.getParameterTypes();
            if (types.length == 0 || types[0] != String.class) continue;

            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        String packageName = (String) param.args[0];
                        if (packageName == null || !hidden.contains(packageName)) return;

                        int callingUid = Binder.getCallingUid();
                        Integer targetUid = getInfoUid(param.getResult());
                        if (isCallerExemptByUid(targetUid, callingUid)) return;

                        param.setResult(null);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " " + method.getName()
                                + " lookup hook error: " + t);
                    }
                }
            });
            count++;
        }
        return count;
    }

    static int hookResolveInfoMethods(Class<?> cls, Set<String> hidden) {
        int count = 0;
        for (Method method : cls.getDeclaredMethods()) {
            if (!"queryIntentActivitiesInternal".equals(method.getName())
                    || !List.class.isAssignableFrom(method.getReturnType())) continue;

            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object result = param.getResult();
                        if (result instanceof List) {
                            param.setResult(filteredCopy((List<?>) result, hidden));
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " queryIntentActivitiesInternal error: " + t);
                    }
                }
            });
            count++;
        }
        return count;
    }

    static int hookPackagesForUidMethods(Class<?> cls, Set<String> hidden) {
        int count = 0;
        for (Method method : cls.getDeclaredMethods()) {
            if (!"getPackagesForUid".equals(method.getName())
                    || method.getReturnType() != String[].class) continue;

            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        param.setResult(filterPackageNamesForUid(
                                param.getResult(), param.args, hidden));
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " getPackagesForUid error: " + t);
                    }
                }
            });
            count++;
        }
        return count;
    }

    static String[] filterPackageNamesForUid(Object result, Object[] args, Set<String> hidden) {
        if (!(result instanceof String[])) return (String[]) result;
        String[] source = (String[]) result;

        int callingUid = Binder.getCallingUid();
        Integer queriedUid = (args.length > 0 && args[0] instanceof Integer)
                ? (Integer) args[0] : null;
        boolean exempt = isCallerExemptByUid(queriedUid, callingUid);

        List<String> output = new ArrayList<>(source.length);
        for (String name : source) {
            boolean isHidden = name != null && hidden.contains(name);
            if (!isHidden || exempt) output.add(name);
        }
        return output.toArray(new String[0]);
    }
}
