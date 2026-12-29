package com.personal.applisthider;

import static com.personal.applisthider.HiderModule.*;

import android.content.Context;
import android.os.Binder;
import android.content.pm.PackageManager;
import android.content.pm.ApplicationInfo;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/** UID and package identity resolution helpers. */
final class UidResolution {
    private UidResolution() { }

    static Integer extractUid(Object obj) {
        if (obj == null) return null;

        String[] methods = {"getAppId", "getUid"};
        for (String method : methods) {
            try {
                Object v = XposedHelpers.callMethod(obj, method);
                if (v instanceof Integer) return (Integer) v;
            } catch (Throwable ignored) { }
        }

        String[] fields = {"appId", "uid"};
        for (String field : fields) {
            try {
                Object v = XposedHelpers.getObjectField(obj, field);
                if (v instanceof Integer) return (Integer) v;
            } catch (Throwable ignored) { }
        }
        return null;
    }

/**
     * Reads a uid straight off a PackageManager result object: ApplicationInfo
     * has it directly (public field `uid`), PackageInfo and ResolveInfo carry
     * it one or two fields down (applicationInfo[.applicationInfo].uid).
     */
    static Integer getInfoUid(Object item) {
        if (item == null) return null;

        try {
            Object v = XposedHelpers.getObjectField(item, "uid");
            if (v instanceof Integer) return (Integer) v;
        } catch (Throwable ignored) { }

        try {
            Object appInfo = XposedHelpers.getObjectField(item, "applicationInfo");
            Integer v = extractUidField(appInfo);
            if (v != null) return v;
        } catch (Throwable ignored) { }

        try {
            Object activityInfo = XposedHelpers.getObjectField(item, "activityInfo");
            if (activityInfo != null) {
                Object appInfo = XposedHelpers.getObjectField(activityInfo, "applicationInfo");
                Integer v = extractUidField(appInfo);
                if (v != null) return v;
            }
        } catch (Throwable ignored) { }

        return null;
    }

    static Integer extractUidField(Object appInfo) {
        if (appInfo == null) return null;
        try {
            Object v = XposedHelpers.getObjectField(appInfo, "uid");
            if (v instanceof Integer) return (Integer) v;
        } catch (Throwable ignored) { }
        return null;
    }

    static boolean isPackageNotFoundException(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof android.content.pm.PackageManager.NameNotFoundException) {
                return true;
            }
        }
        return false;
    }

/**
     * Resolves a package's full UID only when it is installed for the specified
     * Android user. getPackageUid() is insufficient here: Android can calculate
     * a per-user UID from the globally known package even when that package is
     * not installed for that user.
     *
     * MATCH_UNINSTALLED_PACKAGES makes getApplicationInfo() return known
     * uninstalled packages too; FLAG_INSTALLED then provides the authoritative
     * per-user install state. A null result means the package is not known.
     * The lookup runs as system_server so AppsFilter cannot hide the package.
     */
    static PackageUidLookup resolvePackageUid(String packageName, int userId) {
        long token = Binder.clearCallingIdentity();
        try {
            Class<?> appGlobalsCls = Class.forName("android.app.AppGlobals");
            Object pmBinder = XposedHelpers.callStaticMethod(appGlobalsCls, "getPackageManager");
            if (pmBinder == null) {
                return new PackageUidLookup(LookupStatus.QUERY_ERROR, null);
            }

            Object appInfo = XposedHelpers.callMethod(pmBinder, "getApplicationInfo",
                    packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES, userId);
            if (appInfo == null) {
                return new PackageUidLookup(LookupStatus.NOT_FOUND, null);
            }

            int flags = XposedHelpers.getIntField(appInfo, "flags");
            if ((flags & ApplicationInfo.FLAG_INSTALLED) == 0) {
                return new PackageUidLookup(LookupStatus.NOT_FOUND, null);
            }

            Integer uid = extractUidField(appInfo);
            if (uid == null || uid < 0) {
                return new PackageUidLookup(LookupStatus.QUERY_ERROR, null);
            }
            return new PackageUidLookup(LookupStatus.FOUND, uid);
        } catch (Throwable t) {
            if (isPackageNotFoundException(t)) {
                return new PackageUidLookup(LookupStatus.NOT_FOUND, null);
            }
            XposedBridge.log(TAG + " resolvePackageUid failed for " + packageName
                    + " user=" + userId + ": " + t);
            return new PackageUidLookup(LookupStatus.QUERY_ERROR, null);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

/**
     * android.app.AppGlobals.getPackageManager() returns the system's
     * IPackageManager Binder directly; called from inside system_server that
     * resolves to the real local instance, the same way
     * ActivityManager.getService() does for AMS. This is tried first because
     * it works even when no usable Context exists yet (confirmed on device:
     * systemContext.getPackageManager() returned null in at least one call
     * path, throwing an NPE from getPackagesForUid). The system Context path
     * is kept as a fallback in case AppGlobals isn't available on some build.
     *
     * Both lookups below re-enter our own hooked getPackagesForUid
     * (PackageManagerService/ComputerEngine). That hook filters hidden
     * packages out for whatever the CURRENT Binder calling identity is —
     * which, without clearing it first, is still the original caller's
     * (e.g. shell uid 2000) here, since we're running inside its Binder
     * transaction. That caused a self-inflicted gap: asking "does this uid
     * have a hidden package?" filtered the hidden package out of the
     * internal answer too, so this always returned null for a hidden
     * package's uid, and killUid/setUidMode never fired even once their own
     * uid-resolution bugs were fixed. Binder.clearCallingIdentity() sets the
     * calling identity to this process's own (system_server, uid 1000),
     * which isCallerExemptByUid treats as exempt (system, not the Settings
     * process) — so the internal lookup sees the hidden package. Always
     * restored in finally so the ongoing hook's real caller identity isn't
     * altered for anything after this returns.
     */
    static PackageNamesLookup resolvePackagesForUid(int uid) {
        long token = Binder.clearCallingIdentity();
        try {
            try {
                Class<?> appGlobalsCls = Class.forName("android.app.AppGlobals");
                Object pmBinder = XposedHelpers.callStaticMethod(appGlobalsCls, "getPackageManager");
                if (pmBinder != null) {
                    Object result = XposedHelpers.callMethod(pmBinder, "getPackagesForUid", uid);
                    if (result instanceof String[]) {
                        String[] names = (String[]) result;
                        return new PackageNamesLookup(
                                names.length == 0 ? LookupStatus.NOT_FOUND : LookupStatus.FOUND,
                                names);
                    }
                    if (result == null) {
                        return new PackageNamesLookup(LookupStatus.NOT_FOUND, new String[0]);
                    }
                    throw new IllegalStateException("getPackagesForUid returned "
                            + result.getClass().getName() + " instead of String[]");
                }
            } catch (Throwable t) {
                if (loggedUidPackageResolveError.compareAndSet(false, true)) {
                    XposedBridge.log(TAG + " resolvePackagesForUid: IPackageManager lookup "
                            + "failed for uid=" + uid + ": " + t);
                }
                // Try the Context-based PackageManager path before declaring an error.
            }

            try {
                Context context = getSystemContext();
                if (context != null) {
                    android.content.pm.PackageManager pm = context.getPackageManager();
                    if (pm != null) {
                        String[] names = pm.getPackagesForUid(uid);
                        if (names == null || names.length == 0) {
                            return new PackageNamesLookup(
                                    LookupStatus.NOT_FOUND, new String[0]);
                        }
                        return new PackageNamesLookup(LookupStatus.FOUND, names);
                    }
                }
                throw new IllegalStateException("system Context/PackageManager unavailable");
            } catch (Throwable t) {
                if (loggedUidPackageResolveError.compareAndSet(false, true)) {
                    XposedBridge.log(TAG + " resolvePackagesForUid: fallback failed for uid="
                            + uid + ": " + t);
                }
                return new PackageNamesLookup(LookupStatus.QUERY_ERROR, new String[0]);
            }
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }
}
