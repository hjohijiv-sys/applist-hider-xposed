package com.personal.applisthider;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.FileReader;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private ExecutorService loadExecutor;
    private TextView statusView;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        statusView = new TextView(this);
        statusView.setText("AppList Hider\n\nChecking protection status...");
        statusView.setPadding(48, 72, 48, 48);
        statusView.setTextSize(16);
        setContentView(statusView);
        loadExecutor = Executors.newSingleThreadExecutor();
        loadExecutor.execute(() -> {
            Set<String> hidden = HiddenListStore.load();
            String report = HookStatusStore.readForUi();
            String display = buildDisplay(hidden.size(), report);
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) statusView.setText(display);
            });
        });
    }

    private String currentBootId() {
        try (BufferedReader r = new BufferedReader(
                new FileReader("/proc/sys/kernel/random/boot_id"))) {
            String value = r.readLine();
            return value == null ? "unknown" : value.trim();
        } catch (Throwable t) { return "unknown"; }
    }

    private String buildDisplay(int hiddenCount, String report) {
        StringBuilder b = new StringBuilder("AppList Hider\n\n")
                .append(hiddenCount).append(" hidden package(s)\n\n");
        if (report == null || report.trim().isEmpty()) {
            b.append("PROTECTION STATUS: UNKNOWN\n")
             .append("No system_server report was found. Check module activation and reboot.");
            return b.toString();
        }

        String[] lines = report.split("\\n");
        String boot = "unknown";
        int ok = 0, failed = 0, requiredGroups = -1, entries = 0;
        StringBuilder details = new StringBuilder();
        for (String line : lines) {
            if (line.startsWith("bootId=")) boot = line.substring(7);
            else if (line.startsWith("requiredGroups=")) {
                try { requiredGroups = Integer.parseInt(line.substring(15)); }
                catch (Throwable ignored) { requiredGroups = -1; }
            } else if (line.contains("|")) {
                entries++;
                String[] parts = line.split("\\|", 3);
                if (parts.length >= 2) {
                    boolean good = "OK".equals(parts[1]);
                    if (good) ok++; else failed++;
                    details.append(good ? "✓ " : "✗ ")
                           .append(parts[0]).append(": ")
                           .append(parts.length > 2 ? parts[2] : parts[1]).append('\n');
                }
            }
        }

        String currentBoot = currentBootId();
        if ("unknown".equals(boot) || "unknown".equals(currentBoot) || !boot.equals(currentBoot)) {
            b.append("PROTECTION STATUS: UNKNOWN\n")
             .append("No valid report for the current boot. Ensure the module is enabled and reboot.");
        } else if (requiredGroups > 0 && entries == requiredGroups
                && ok == requiredGroups && failed == 0) {
            b.append("PROTECTION STATUS: ACTIVE\nAll required enforcement hook groups installed.");
        } else if (ok == 0) {
            b.append("PROTECTION STATUS: COMPROMISED\nNo essential hook group was confirmed.");
        } else {
            b.append("PROTECTION STATUS: PARTIAL\nSome essential hook groups failed or are unconfirmed.");
        }
        if (requiredGroups <= 0 || entries != requiredGroups) {
            b.append("\nStatus report incomplete: expected ")
             .append(requiredGroups).append(" groups, found ").append(entries).append(".");
        }
        b.append("\nBoot ID: ").append(boot).append("\n\n").append(details);
        return b.append("\n\nEnable this module in Vector/LSPosed (scope: android) and reboot after changes.").toString();
    }

    @Override protected void onDestroy() {
        if (loadExecutor != null) loadExecutor.shutdownNow();
        super.onDestroy();
    }
}
