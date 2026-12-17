package com.personal.applisthider;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Activity mínima: só existe para o módulo aparecer no LSPosed Manager
 * e mostrar quantos packages estão na lista de ocultos no momento.
 */
public class MainActivity extends Activity {
    private ExecutorService loadExecutor;
    private TextView statusView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        statusView = new TextView(this);
        statusView.setText("applist-hider-xposed\n\nLendo lista de pacotes...");
        statusView.setPadding(48, 96, 48, 48);
        statusView.setTextSize(16);
        setContentView(statusView);

        // Never run the privileged file-read fallback on Android's main thread.
        loadExecutor = Executors.newSingleThreadExecutor();
        loadExecutor.execute(() -> {
            Set<String> hidden = HiddenListStore.load();
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                statusView.setText("applist-hider-xposed\n\n"
                        + hidden.size() + " package(s) em " + HiddenListStore.LIST_PATH
                        + "\n\nAtive este módulo no LSPosed Manager\nescopo: android (system)\ne reinicie o aparelho.");
            });
        });
    }

    @Override
    protected void onDestroy() {
        if (loadExecutor != null) {
            loadExecutor.shutdownNow();
        }
        super.onDestroy();
    }
}
