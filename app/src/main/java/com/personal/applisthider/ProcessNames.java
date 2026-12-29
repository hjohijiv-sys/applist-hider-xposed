package com.personal.applisthider;

import static com.personal.applisthider.HiderModule.getPackageManagerService;
import static com.personal.applisthider.HiderModule.logIsolatedResolveErrorOnce;

import java.io.BufferedReader;
import java.io.FileReader;

import de.robv.android.xposed.XposedHelpers;

/** Reads process command names and resolves isolated-process owners. */
final class ProcessNames {
    private ProcessNames() { }

    static boolean processNameIs(int pid, String expected) {
            try (BufferedReader reader = new BufferedReader(
                    new FileReader("/proc/" + pid + "/cmdline"))) {
                char[] buf = new char[256];
                int n = reader.read(buf);
                if (n <= 0) return false;
                String cmdline = new String(buf, 0, n).split("\u0000")[0];
                return expected.equals(cmdline);
            } catch (Throwable t) {
                return false;
            }
        }

    static String processName(int pid) {
            try (BufferedReader reader = new BufferedReader(
                    new FileReader("/proc/" + pid + "/cmdline"))) {
                char[] buf = new char[256];
                int n = reader.read(buf);
                if (n <= 0) return "?";
                return new String(buf, 0, n).split("\u0000")[0];
            } catch (Throwable t) {
                return "?";
            }
        }

    static Integer resolveIsolatedOwnerUid(int isolatedUid) {
            Object pms = getPackageManagerService();
            if (pms == null) return null;
    
            try {
                Object lock = null;
                try {
                    lock = XposedHelpers.getObjectField(pms, "mLock");
                } catch (Throwable ignored) { }
                if (lock == null) {
                    try {
                        lock = XposedHelpers.getObjectField(pms, "mPackages");
                    } catch (Throwable ignored) { }
                }
                if (lock == null) {
                    logIsolatedResolveErrorOnce("PackageManagerService lock (mLock/mPackages) not found");
                    return null;
                }
    
                synchronized (lock) {
                    Object isolatedOwners = XposedHelpers.getObjectField(pms, "mIsolatedOwners");
                    Object owner = XposedHelpers.callMethod(
                            isolatedOwners, "get", isolatedUid, -1);
                    if (owner instanceof Integer && ((Integer) owner) >= 0) {
                        return (Integer) owner;
                    }
                }
                return null;
            } catch (Throwable t) {
                logIsolatedResolveErrorOnce("PackageManagerService mIsolatedOwners lookup failed: " + t);
                return null;
            }
        }
}
