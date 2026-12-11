package com.personal.applisthider;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import android.os.Binder;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Selectively filters PackageManager query results in system_server.
 * Target framework: Android 12 / API 31 (Moto G22).
 */
public class HiderModule implements IXposedHookLoadPackage {

    private static final String TAG = "[AppListHider]";

    /**
     * Set view that always reads HiddenListStore.live at call time, instead
     * of a snapshot captured when hooks were installed. This is what lets
     * hidden.list be edited (via HiddenListWatcher) without rebooting.
     */
    private static final class LiveHiddenSet extends AbstractSet<String> {
        @Override public boolean contains(Object o) { return HiddenListStore.live.contains(o); }
        @Override public int size() { return HiddenListStore.live.size(); }
        @Override public Iterator<String> iterator() { return HiddenListStore.live.iterator(); }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"android".equals(lpparam.packageName)) return;

        HiddenListStore.reload("system_server");
        XposedBridge.log(TAG + " loaded; " + HiddenListStore.live.size()
                + " package(s) in hidden list");

        // Hooks are installed unconditionally (even starting from an empty
        // list): they consult the live set on every call, so a package
        // added to hidden.list later is picked up without reinstalling
        // hooks or rebooting.
        Set<String> hidden = new LiveHiddenSet();

        hookAppsFilter(lpparam, hidden);
        hookComputerEngine(lpparam, hidden);
        hookPackageManagerService(lpparam, hidden);
        hookActivityManagerService(lpparam, hidden);

        HiddenListWatcher.start();
    }

    /**
     * Confirmed device signature:
     * shouldFilterApplication(int callingUid, SettingBase, PackageSetting, int).
     * Argument index 2 is the target PackageSetting.
     *
     * Keep packages visible to the Android system itself. Framework services
     * such as LauncherAppsService enumerate packages during system_server
     * startup and may rely on complete PackageManager metadata.
     */
    private void hookAppsFilter(XC_LoadPackage.LoadPackageParam lpparam,
                                Set<String> hidden) {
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
                            // AppsFilter argument 0 is the requesting UID.
                            // UID 1000 is SYSTEM_UID; never hide packages from it.
                            if (param.args.length > 0
                                    && param.args[0] instanceof Integer
                                    && ((Integer) param.args[0])
                                    == android.os.Process.SYSTEM_UID) {
                                return;
                            }

                            if (Boolean.TRUE.equals(param.getResult())) return;
                            String name = extractPackageName(param.args[2]);
                            if (name != null && hidden.contains(name)) {
                                param.setResult(true);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " AppsFilter error: " + t);
                        }
                    }
                });
                count++;
            }
            XposedBridge.log(TAG + " AppsFilter hooks installed: " + count);
            if (count == 0) {
                XposedBridge.log(TAG + " WARNING: shouldFilterApplication not found");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " failed to hook AppsFilter: " + t);
        }
    }

    private String extractPackageName(Object setting) {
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

    private void hookComputerEngine(XC_LoadPackage.LoadPackageParam lpparam,
                                    Set<String> hidden) {
        Class<?> cls = null;
        String[] candidates = {
                "com.android.server.pm.PackageManagerService$ComputerEngine",
                "com.android.server.pm.ComputerEngine"
        };
        for (String candidate : candidates) {
            try {
                cls = XposedHelpers.findClass(candidate, lpparam.classLoader);
                XposedBridge.log(TAG + " found ComputerEngine: " + candidate);
                break;
            } catch (Throwable ignored) { }
        }
        if (cls == null) {
            XposedBridge.log(TAG + " ERROR: ComputerEngine class not found");
            return;
        }

        int listCount = hookListMethods(cls, hidden);
        int lookupCount = hookLookupMethods(cls, hidden);
        int resolveCount = hookResolveInfoMethods(cls, hidden);
        int uidCount = hookPackagesForUidMethods(cls, hidden);
        XposedBridge.log(TAG + " ComputerEngine hooks: lists=" + listCount
                + ", lookups=" + lookupCount + ", activities=" + resolveCount
                + ", uidPackages=" + uidCount);
    }

    /**
     * Device inspection shows getInstalledPackages is on ComputerEngine,
     * while getInstalledApplications is implemented by the outer PMS class.
     */
    private void hookPackageManagerService(XC_LoadPackage.LoadPackageParam lpparam,
                                           Set<String> hidden) {
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.pm.PackageManagerService", lpparam.classLoader);
            int listCount = 0;
            int uidCount = 0;

            for (Method method : cls.getDeclaredMethods()) {
                String name = method.getName();
                if ("getInstalledApplications".equals(name)
                        || "getInstalledApplicationsListInternal".equals(name)) {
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
                    listCount++;
                } else if ("getPackagesForUid".equals(name)) {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                param.setResult(filterPackageNames(param.getResult(), hidden));
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + " getPackagesForUid error: " + t);
                            }
                        }
                    });
                    uidCount++;
                }
            }
            XposedBridge.log(TAG + " PackageManagerService hooks: applicationLists="
                    + listCount + ", uidPackages=" + uidCount);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " failed to hook PackageManagerService: " + t);
        }
    }

    /**
     * Blocks forceStopPackage(String, int) and killBackgroundProcesses(String, int)
     * on ActivityManagerService for hidden packages, unless the caller is uid 0
     * (root). This closes the "no-root force-stop" gap: without this, an
     * unprivileged caller (e.g. shell/adb, uid 2000) could still kill a hidden
     * app even though it can't find it through PackageManager.
     */
    private void hookActivityManagerService(XC_LoadPackage.LoadPackageParam lpparam,
                                            Set<String> hidden) {
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.server.am.ActivityManagerService", lpparam.classLoader);
            int count = 0;
            String[] names = {"forceStopPackage", "killBackgroundProcesses"};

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
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            String packageName = (String) param.args[0];
                            if (packageName == null || !hidden.contains(packageName)) return;
                            if (Binder.getCallingUid() == 0) return; // root allowed

                            param.setResult(null);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " " + method.getName()
                                    + " block error: " + t);
                        }
                    }
                });
                count++;
            }
            XposedBridge.log(TAG + " ActivityManagerService hooks: stop/kill=" + count);
            if (count == 0) {
                XposedBridge.log(TAG
                        + " WARNING: forceStopPackage/killBackgroundProcesses not found");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " failed to hook ActivityManagerService: " + t);
        }
    }

    private int hookListMethods(Class<?> cls, Set<String> hidden) {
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

    private Object filterListResult(Object result, Set<String> hidden) throws Throwable {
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

    private List<Object> filteredCopy(List<?> source, Set<String> hidden) {
        List<Object> output = new ArrayList<>(source.size());
        for (Object item : source) {
            String packageName = getInfoPackageName(item);
            if (packageName == null || !hidden.contains(packageName)) output.add(item);
        }
        return output;
    }

    private String getInfoPackageName(Object item) {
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

    private int hookLookupMethods(Class<?> cls, Set<String> hidden) {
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
            count++;
        }
        return count;
    }

    private int hookResolveInfoMethods(Class<?> cls, Set<String> hidden) {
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

    private int hookPackagesForUidMethods(Class<?> cls, Set<String> hidden) {
        int count = 0;
        for (Method method : cls.getDeclaredMethods()) {
            if (!"getPackagesForUid".equals(method.getName())
                    || method.getReturnType() != String[].class) continue;

            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        param.setResult(filterPackageNames(param.getResult(), hidden));
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " getPackagesForUid error: " + t);
                    }
                }
            });
            count++;
        }
        return count;
    }

    private String[] filterPackageNames(Object result, Set<String> hidden) {
        if (!(result instanceof String[])) return (String[]) result;
        String[] source = (String[]) result;
        List<String> output = new ArrayList<>(source.length);
        for (String name : source) {
            if (name == null || !hidden.contains(name)) output.add(name);
        }
        return output.toArray(new String[0]);
    }
}
