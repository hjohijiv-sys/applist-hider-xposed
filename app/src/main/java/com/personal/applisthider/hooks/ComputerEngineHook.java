package com.personal.applisthider;

import static com.personal.applisthider.HiderModule.TAG;

import java.util.Set;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** ComputerEngine package visibility and lookup hooks. */
final class ComputerEngineHook {
    private ComputerEngineHook() { }

    static void hookComputerEngine(XC_LoadPackage.LoadPackageParam lpparam,
                                        Set<String> hidden) {
            HookStatusStore.begin("ComputerEngine");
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
                HookStatusStore.record("ComputerEngine", false, "class not found");
                XposedBridge.log(TAG + " ERROR: ComputerEngine class not found");
                return;
            }
    
            try {
                int listCount = ListLookupHooks.hookListMethods(cls, hidden);
                int lookupCount = ListLookupHooks.hookLookupMethods(cls, hidden);
                int resolveCount = ListLookupHooks.hookResolveInfoMethods(cls, hidden);
                int uidCount = ListLookupHooks.hookPackagesForUidMethods(cls, hidden);
                HookStatusStore.record("ComputerEngine",
                        listCount > 0 && lookupCount > 0 && resolveCount > 0 && uidCount > 0,
                        "lists=" + listCount + ", lookups=" + lookupCount
                                + ", activities=" + resolveCount + ", uidPackages=" + uidCount);
                XposedBridge.log(TAG + " ComputerEngine hooks: lists=" + listCount
                        + ", lookups=" + lookupCount + ", activities=" + resolveCount
                        + ", uidPackages=" + uidCount);
            } catch (Throwable t) {
                HookStatusStore.record("ComputerEngine", false,
                        "installation error: " + t.getClass().getSimpleName());
                XposedBridge.log(TAG + " failed to hook ComputerEngine methods: " + t);
            }
        }
}
