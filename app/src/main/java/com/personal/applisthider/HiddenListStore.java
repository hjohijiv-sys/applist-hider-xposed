package com.personal.applisthider;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.HashSet;
import java.util.Set;

import android.util.Log;

/**
 * Reads the hidden package list and records enough diagnostics to distinguish
 * a missing file, an unreadable file, and a successful (possibly empty) read.
 */
public final class HiddenListStore {

    public static final String LIST_PATH = "/data/local/tmp/applist-hider/hidden.list";

    private HiddenListStore() {}

    public static Set<String> load() {
        return load("Activity");
    }

    public static Set<String> load(String caller) {
        Set<String> result = new HashSet<>();
        File file = new File(LIST_PATH);

        try {
            boolean exists = file.exists();
            boolean isFile = file.isFile();
            boolean canRead = file.canRead();
            long length = file.length();

            log(caller, "list access: path=" + file.getAbsolutePath()
                    + ", exists=" + exists
                    + ", isFile=" + isFile
                    + ", canRead=" + canRead
                    + ", length=" + length);

            if (!exists || !isFile) {
                log(caller, "list unavailable; returning empty set");
                return result;
            }

            int lineCount = 0;
            try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    lineCount++;
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    result.add(line);
                }
            }

            log(caller, "list read successfully: lines=" + lineCount
                    + ", packages=" + result.size());
        } catch (Throwable error) {
            Log.e("AppListHider", "[" + caller + "] list read failed: "
                    + error.getClass().getName() + ": "
                    + String.valueOf(error.getMessage()), error);
        }

        return result;
    }

    private static void log(String caller, String message) {
        Log.i("AppListHider", "[" + caller + "] " + message);
    }
}
