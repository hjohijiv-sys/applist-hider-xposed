package com.personal.applisthider;

import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** Persists the current system_server hook health report for the app UI. */
public final class HookStatusStore {
    private static final String TAG = "AppListHider";
    private static final String PATH = "/data/system/applist-hider/hooks.status";
    private static final Map<String, Entry> entries = new LinkedHashMap<>();
    private static final String[] REQUIRED_GROUPS = {
        "HiddenList", "AppsFilter", "ComputerEngine", "PackageManagerService",
        "ActivityManagerService", "ActivityTaskManagerService", "Uninstall",
        "ClearUserData", "KillExtras", "SharedUidKillProcessFiltering",
        "AppOpsService", "RevokePermission", "EnableSuspendHidden", "NetworkPolicy",
        "AppHibernation", "AppIdleState"
    };
    private static String bootId = "unknown";
    private static final class Entry {
        final boolean ok; final String detail;
        Entry(boolean ok, String detail) { this.ok = ok; this.detail = detail; }
    }
    private HookStatusStore() {}

    public static synchronized void beginBoot() {
        entries.clear();
        bootId = readBootId();
        for (String group : REQUIRED_GROUPS) {
            entries.put(group, new Entry(false, "installation not confirmed"));
        }
        persist();
    }
    public static synchronized void begin(String name) {
        entries.put(name, new Entry(false, "installation not confirmed"));
        persist();
    }
    public static synchronized void recordCount(String name, int installed, int required,
                                                 String detail) {
        record(name, required > 0 && installed >= required,
                detail + " (installed=" + installed + "/" + required + ")");
    }
    public static synchronized void record(String name, boolean ok, String detail) {
        entries.put(name, new Entry(ok, detail == null ? "" : detail.replace('\n', ' ')));
        persist();
        Log.i(TAG, "[HookStatus] " + name + "=" + (ok ? "OK" : "FAILED") + " (" + detail + ")");
    }
    private static String readBootId() {
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/sys/kernel/random/boot_id"))) {
            String value = r.readLine(); return value == null ? "unknown" : value.trim();
        } catch (Throwable t) { return "unknown"; }
    }
    private static void persist() {
        File target = new File(PATH), temp = new File(PATH + ".tmp");
        try {
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (FileWriter w = new FileWriter(temp, false)) {
                w.write("bootId=" + bootId + "\n");
                w.write("requiredGroups=" + REQUIRED_GROUPS.length + "\n");
                for (Map.Entry<String, Entry> e : entries.entrySet()) {
                    w.write(e.getKey() + "|" + (e.getValue().ok ? "OK" : "FAILED")
                            + "|" + e.getValue().detail.replace('|', '/') + "\n");
                }
            }
            temp.setReadable(false, false); temp.setWritable(false, false);
            temp.setReadable(true, true); temp.setWritable(true, true);
            if (!temp.renameTo(target)) {
                try (FileWriter w = new FileWriter(target, false);
                     BufferedReader r = new BufferedReader(new FileReader(temp))) {
                    String line; while ((line = r.readLine()) != null) w.write(line + "\n");
                }
                temp.delete();
            }
            target.setReadable(false, false); target.setWritable(false, false);
            target.setReadable(true, true); target.setWritable(true, true);
        } catch (Throwable t) {
            Log.e(TAG, "[HookStatus] could not persist hook status", t);
        }
    }

    /** Reads via root because /data/system is intentionally not app-readable. */
    public static String readForUi() {
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", "cat " + PATH).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new java.io.InputStreamReader(p.getInputStream()))) {
                String line; while ((line = r.readLine()) != null) out.append(line).append('\n');
            }
            if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) || p.exitValue() != 0) {
                if (p != null) p.destroyForcibly();
                return null;
            }
            return out.toString();
        } catch (Throwable t) {
            if (p != null) p.destroyForcibly();
            return null;
        }
    }
}
