package com.personal.applisthider;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private ExecutorService loadExecutor;
    private TextView statusView;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        statusView = new TextView(this);
        statusView.setText("AppList Hider\\n\\nChecking protection status...");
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

    private String buildDisplay(int hiddenCount, String report) {
        StringBuilder b = new StringBuilder("AppList Hider\\n\\n")
                .append(hiddenCount).append(" hidden package(s)\\n\\n");
        if (report == null || report.trim().isEmpty()) {
            b.append("PROTECTION STATUS: UNKNOWN\\n")
             .append("No current system_server report was found. Check module activation and reboot.");
        } else {
            String[] lines = report.split("\\n");
            String boot = "unknown";
            int ok = 0, failed = 0;
            StringBuilder details = new StringBuilder();
            for (String line : lines) {
                if (line.startsWith("bootId=")) boot = line.substring(7);
                else if (line.contains("|")) {
                    String[] parts = line.split("\\|", 3);
                    if (parts.length >= 2) {
                        boolean good = "OK".equals(parts[1]);
                        if (good) ok++; else failed++;
                        details.append(good ? "✓ " : "✗ ")
                               .append(parts[0]).append(": ")
                               .append(parts.length > 2 ? parts[2] : parts[1]).append('\\n');
                    }
                }
            }
            if (ok == 0 && failed == 0) b.append("PROTECTION STATUS: UNKNOWN\\nNo hooks reported.");
            else if (failed == 0 && ok >= 4) b.append("PROTECTION STATUS: ACTIVE\\nAll tracked essential hooks installed.");
            else if (ok == 0) b.append("PROTECTION STATUS: COMPROMISED\\nNo essential hook installation confirmed.");
            else b.append("PROTECTION STATUS: PARTIAL\\nSome essential hooks failed or are not confirmed.");
            b.append("\\nBoot ID: ").append(boot).append("\\n\\n").append(details);
        }
        return b.append("\\n\\nEnable this module in Vector/LSPosed (scope: android) and reboot after changes.").toString();
    }

    @Override protected void onDestroy() {
        if (loadExecutor != null) loadExecutor.shutdownNow();
        super.onDestroy();
    }
}
