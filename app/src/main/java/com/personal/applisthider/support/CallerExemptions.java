package com.personal.applisthider;

import static com.personal.applisthider.HiderModule.*;
import static com.personal.applisthider.UidResolution.*;
import static com.personal.applisthider.ProcessNames.processNameIs;
import static com.personal.applisthider.ProcessNames.resolveIsolatedOwnerUid;

import android.os.Binder;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/** Rules defining which callers are exempt from hidden-package filtering. */
final class CallerExemptions {
    private CallerExemptions() { }

/**
     * Whether `callingUid` should keep seeing a hidden package whose uid is
     * `targetUid` (null if unknown, treated as "not exempt").
     */
    static boolean isCallerExemptByUid(Integer targetUid, int callingUid) {
        if (callingUid == 0) return true; // root sees/can do everything
        // TEMPORARY diagnostic bypass: allow shell (uid 2000) to resolve hidden
        // packages so suspension hooks can be tested independently of visibility.
        if (callingUid == 2000 && isVisibilityDiagnosticBypassEnabled()) return true;
        int callingAppId = callingUid % PER_USER_RANGE;
        int callingPid = Binder.getCallingPid();

        if (callingAppId == SYSTEM_APP_ID) {
            return !processNameIs(callingPid, SETTINGS_PACKAGE);
        }

        if (callingAppId >= ISOLATED_APP_ID_MIN && callingAppId <= ISOLATED_APP_ID_MAX) {
            Integer ownerUid = resolveIsolatedOwnerUid(callingUid);
            if (ownerUid == null || targetUid == null) return false;
            // Both values are full UIDs. Preserve the user component:
            // an isolated process is exempt only for its owning app in the
            // same Android user, not merely an app with the same appId.
            return ownerUid.equals(targetUid);
        }

        if (isSystemUiCaller(callingPid, callingUid)) {
            return true;
        }

        // Compare full UIDs so identical appIds in different users
        // cannot grant each other the self-visibility exemption.
        return targetUid != null && targetUid == callingUid;
    }

/** Temporary test-only property gate; defaults to disabled. */
    static boolean isVisibilityDiagnosticBypassEnabled() {
        try {
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            Object enabled = XposedHelpers.callStaticMethod(systemProperties, "getBoolean",
                    "persist.sys.applisthider.test_visibility_bypass", false);
            return Boolean.TRUE.equals(enabled);
        } catch (Throwable ignored) {
            return false;
        }
    }

/**
     * SystemUI is exempt only when both the Binder caller UID and process name
     * match the real SystemUI package for that Android user. Process names are
     * self-declared and therefore cannot establish caller identity on their own.
     *
     * A failed package lookup denies only the exemption; normal caller handling
     * continues. This avoids granting visibility on an ambiguous identity.
     */
    static boolean isSystemUiCaller(int callingPid, int callingUid) {
        int userId = callingUid / PER_USER_RANGE;
        PackageUidLookup lookup = resolvePackageUid(SYSTEMUI_PACKAGE, userId);
        if (lookup.status != LookupStatus.FOUND || lookup.uid == null) {
            if (loggedSystemUiIdentityError.compareAndSet(false, true)) {
                XposedBridge.log(TAG + " SystemUI exemption unavailable: package UID "
                        + "lookup failed for user=" + userId + " status=" + lookup.status);
            }
            return false;
        }

        return lookup.uid == callingUid
                && processNameIs(callingPid, SYSTEMUI_PACKAGE);
    }

/**
     * Allows a hidden package to manage itself. Exclusive UIDs retain the
     * original UID-based behavior. Shared UIDs require the calling process
     * itself to be attributable only to the target package.
     *
     * Capture Binder identity before any helper clears it. Every ambiguous or
     * unavailable piece of process metadata fails closed.
     */
    static boolean isSelfCallerForPackage(String packageName, int userId) {
        final int callingUid = Binder.getCallingUid();
        final int callingPid = Binder.getCallingPid();
        if (packageName == null || userId < 0 || callingPid <= 0) return false;

        PackageUidLookup targetLookup = resolvePackageUid(packageName, userId);
        if (targetLookup.status != LookupStatus.FOUND || targetLookup.uid == null
                || targetLookup.uid != callingUid) {
            XposedBridge.log(TAG + " self-management denied for " + packageName
                    + ": target UID mismatch/unavailable (callerUid=" + callingUid
                    + ", user=" + userId + ", lookup=" + targetLookup.status + ")");
            return false;
        }

        PackageNamesLookup packagesLookup = resolvePackagesForUid(callingUid);
        if (packagesLookup.status != LookupStatus.FOUND
                || packagesLookup.packageNames == null) {
            XposedBridge.log(TAG + " self-management denied for " + packageName
                    + ": shared-UID package lookup failed (uid=" + callingUid
                    + ", status=" + packagesLookup.status + ")");
            return false;
        }

        boolean targetPresent = false;
        for (String name : packagesLookup.packageNames) {
            if (packageName.equals(name)) targetPresent = true;
        }
        if (!targetPresent) {
            XposedBridge.log(TAG + " self-management denied for " + packageName
                    + ": target absent from UID package list (uid=" + callingUid + ")");
            return false;
        }

        if (packagesLookup.packageNames.length == 1) {
            return true;
        }

        return isExclusiveSharedUidProcess(packageName, callingUid, callingPid,
                packagesLookup.packageNames);
    }

/**
     * Android 12 AMS validation for a caller whose UID belongs to multiple
     * packages. mPidsSelfLocked maps the captured Binder PID to ProcessRecord;
     * mProcLock protects process metadata including instrumentation/deps.
     */
    static boolean isExclusiveSharedUidProcess(
            String targetPackage, int callingUid, int callingPid, String[] sharedPackages) {
        try {
            Object ams = getActivityManagerService();
            if (ams == null) return false;

            Object pidMap = XposedHelpers.getObjectField(ams, "mPidsSelfLocked");
            Object processRecord;
            synchronized (pidMap) {
                processRecord = XposedHelpers.callMethod(pidMap, "get", callingPid);
            }
            if (processRecord == null) return false;

            int processUid = XposedHelpers.getIntField(processRecord, "uid");
            boolean isolated = XposedHelpers.getBooleanField(processRecord, "isolated");
            Object info = XposedHelpers.getObjectField(processRecord, "info");
            String primaryPackage = (String) XposedHelpers.getObjectField(info, "packageName");
            if (processUid != callingUid || isolated
                    || !targetPackage.equals(primaryPackage)) {
                return false;
            }

            Object procLock = XposedHelpers.getObjectField(ams, "mProcLock");
            synchronized (procLock) {
                if (XposedHelpers.callMethod(
                        processRecord, "getActiveInstrumentation") != null) {
                    return false;
                }

                Object packageList = XposedHelpers.callMethod(processRecord, "getPkgList");
                Object packageNames = XposedHelpers.callMethod(packageList, "getPackageList");
                if (!(packageNames instanceof String[])) return false;
                String[] processPackages = (String[]) packageNames;
                if (processPackages.length != 1
                        || !targetPackage.equals(processPackages[0])) {
                    return false;
                }

                Object dependencies = XposedHelpers.callMethod(processRecord, "getPkgDeps");
                if (dependencies != null) {
                    for (String sharedPackage : sharedPackages) {
                        if (sharedPackage == null || targetPackage.equals(sharedPackage)) continue;
                        Object contains = XposedHelpers.callMethod(
                                dependencies, "contains", sharedPackage);
                        if (Boolean.TRUE.equals(contains)) return false;
                    }
                }
            }
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + " shared-UID process validation failed closed for "
                    + targetPackage + " (uid=" + callingUid + ", pid=" + callingPid + "): " + t);
            return false;
        }
    }

/** ActivityManager.getService() resolves to the local AMS Binder in system_server. */
    static Object getActivityManagerService() {
        if (activityManagerService != null) return activityManagerService;
        try {
            Class<?> activityManagerClass = Class.forName("android.app.ActivityManager");
            Object service = XposedHelpers.callStaticMethod(activityManagerClass, "getService");
            if (service == null) return null;
            activityManagerService = service;
            return service;
        } catch (Throwable t) {
            XposedBridge.log(TAG + " unable to resolve local ActivityManagerService: " + t);
            return null;
        }
    }
}
