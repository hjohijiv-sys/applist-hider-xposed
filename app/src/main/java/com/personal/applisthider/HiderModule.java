package com.personal.applisthider;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Hides selected packages from PackageManager queries inside system_server.
 *
 * Target: Android 12 / API 31. Internal PMS classes and signatures are
 * implementation details and can vary between vendor builds.
 */
public class HiderModule implements IXposedHookLoadPackage {

    private static final String TAG = "[AppListHider]";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"android".equals(lpparam.packageName)) {
            return;
        }

        Set<String> hidden = HiddenListStore.load();
        XposedBridge.log(TAG + " loaded; " + hidden.size()
                + " package(s) in hidden list");

        if (hidden.isEmpty()) {
            return;
        }

        hookAppsFilter(lpparam, hidden);
        hookComputerEngine(lpparam, hidden);
    }

    /**
     * On this Android 12 build the actual signature is:
     * shouldFilterApplication(int, SettingBase, PackageSetting, int).
     *
     * Argument index 2 (the third parameter) is the target package. Do not scan
     * all arguments: parameter index 1 belongs to the caller and could cause
     * false positives.
     */
    private void hookAppsFilter(XC_LoadPackage.LoadPackageParam lpparam,
                                Set<String> hidden) {
        try {
            Class<?> appsFilterClass = XposedHelpers.findClass(
                    "com.android.server.pm.AppsFilter", lpparam.classLoader);
            int hooked = 0;

            for (Method method : appsFilterClass.getDeclaredMethods()) {
                if (!"shouldFilterApplication".equals(method.getName())
                        || method.getParameterTypes().length != 4) {
                    continue;
                }

                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (Boolean.TRUE.equals(param.getResult())) {
                                return;
                            }

                            Object targetSetting = param.args[2];
                            String packageName = extractPackageName(targetSetting);
                            if (packageName != null && hidden.contains(packageName)) {
                                param.setResult(true);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " AppsFilter hook error: " + t);
                        }
                    }
                });
                hooked++;
            }

            XposedBridge.log(TAG + " AppsFilter hooks installed: " + hooked);
            if (hooked == 0) {
                XposedBridge.log(TAG + " WARNING: no matching shouldFilterApplication method");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " failed to hook AppsFilter: " + t);
        }
    }

    /**
     * PackageSetting on Android 12 exposes its package name through its
     * inherited "name" field. Keep method/field fallbacks for vendor variants.
     */
    private String extractPackageName(Object setting) {
        if (setting == null) return null;

        String[] methods = {"getPackageName", "getName"};
        for (String method : methods) {
            try {
                Object value = XposedHelpers.callMethod(setting, method);
                if (value instanceof String) return (String) value;
            } catch (Throwable ignored) {
                // Try the next representation.
            }
        }

        String[] fields = {"name", "packageName"};
        for (String field : fields) {
            try {
                Object value = XposedHelpers.getObjectField(setting, field);
                if (value instanceof String) return (String) value;
            } catch (Throwable ignored) {
                // Try the next representation.
            }
        }

        try {
            Object pkg = XposedHelpers.callMethod(setting, "getPkg");
            if (pkg != null) {
                Object value = XposedHelpers.callMethod(pkg, "getPackageName");
                if (value instanceof String) return (String) value;
            }
        } catch (Throwable ignored) {
            // The setting may not contain a parsed package object.
        }
        return null;
    }

    /**
     * In this device's framework, ComputerEngine is nested in
     * PackageManagerService, so its binary name is PackageManagerService$ComputerEngine.
     * Hook methods by name and inspect their runtime arguments/results instead
     * of assuming int flags or ParceledListSlice return types.
     */
    private void hookComputerEngine(XC_LoadPackage.LoadPackageParam lpparam,
                                    Set<String> hidden) {
        Class<?> computerEngineClass = null;
        String[] candidates = {
                "com.android.server.pm.PackageManagerService$ComputerEngine",
                "com.android.server.pm.ComputerEngine"
        };

        for (String candidate : candidates) {
            try {
                computerEngineClass = XposedHelpers.findClass(candidate, lpparam.classLoader);
                XposedBridge.log(TAG + " found ComputerEngine: " + candidate);
                break;
            } catch (Throwable ignored) {
                // Try the compatibility name.
            }
        }

        if (computerEngineClass == null) {
            XposedBridge.log(TAG + " ERROR: ComputerEngine class not found");
            return;
        }

        int listHooks = hookListMethods(computerEngineClass, hidden);
        int lookupHooks = hookLookupMethods(computerEngineClass, hidden);

        XposedBridge.log(TAG + " ComputerEngine hooks installed; list="
                + listHooks + ", directLookups=" + lookupHooks);
    }

    private int hookListMethods(Class<?> engineClass, Set<String> hidden) {
        int hooked = 0;

        for (Method method : engineClass.getDeclaredMethods()) {
            final String name = method.getName();
            if (!"getInstalledPackages".equals(name)
                    && !"getInstalledApplications".equals(name)) {
                continue;
            }

            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object filtered = filterListResult(param.getResult(), hidden);
                        if (filtered != null) {
                            param.setResult(filtered);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " " + name + " filtering error: " + t);
                    }
                }
            });
            hooked++;
        }

        return hooked;
    }

    /**
     * Handles both List<T> and ParceledListSlice<T> return values. The latter
     * is rebuilt with its List constructor when possible; otherwise its
     * backing list is modified in place.
     */
    private Object filterListResult(Object result, Set<String> hidden) throws Throwable {
        if (result == null) return null;

        if (result instanceof List) {
            return filteredCopy((List<?>) result, hidden);
        }

        Object rawList = XposedHelpers.callMethod(result, "getList");
        if (!(rawList instanceof List)) return null;

        List<?> original = (List<?>) rawList;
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

    private List<Object> filteredCopy(List<?> source, Set<String> hidden) {
        List<Object> filtered = new ArrayList<>(source.size());
        for (Object item : source) {
            String packageName = getInfoPackageName(item);
            if (packageName == null || !hidden.contains(packageName)) {
                filtered.add(item);
            }
        }
        return filtered;
    }

    private String getInfoPackageName(Object item) {
        if (item == null) return null;
        try {
            Object value = XposedHelpers.getObjectField(item, "packageName");
            return value instanceof String ? (String) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Covers public and internal lookup variants. Their flags parameter may
     * be int or long on different Android 12 vendor implementations.
     */
    private int hookLookupMethods(Class<?> engineClass, Set<String> hidden) {
        int hooked = 0;
        String[] names = {
                "getPackageInfo",
                "getPackageInfoInternal",
                "getPackageInfoInternalBody",
                "getApplicationInfo",
                "getApplicationInfoInternal",
                "getApplicationInfoInternalBody"
        };

        for (Method method : engineClass.getDeclaredMethods()) {
            boolean matchingName = false;
            for (String name : names) {
                if (name.equals(method.getName())) {
                    matchingName = true;
                    break;
                }
            }
            if (!matchingName) continue;

            Class<?>[] parameterTypes = method.getParameterTypes();
            if (parameterTypes.length == 0 || parameterTypes[0] != String.class) {
                continue;
            }

            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        String packageName = (String) param.args[0];
                        if (packageName != null && hidden.contains(packageName)) {
                            param.setResult(null);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " " + method.getName()
                                + " lookup hook error: " + t);
                    }
                }
            });
            hooked++;
        }

        return hooked;
    }
}
