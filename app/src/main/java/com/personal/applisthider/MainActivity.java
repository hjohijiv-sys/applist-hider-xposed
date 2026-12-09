package com.personal.applisthider;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

import java.util.Set;

/**
 * Activity mínima: só existe para o módulo aparecer no LSPosed Manager
 * e mostrar quantos packages estão na lista de ocultos no momento.
 */
public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        Set<String> hidden = HiddenListStore.load();
        tv.setText("applist-hider-xposed\n\n"
                + hidden.size() + " package(s) em " + HiddenListStore.LIST_PATH
                + "\n\nAtive este módulo no LSPosed Manager\nescopo: android (system)\ne reinicie o aparelho.");
        tv.setPadding(48, 96, 48, 48);
        tv.setTextSize(16);
        setContentView(tv);
    }
}
