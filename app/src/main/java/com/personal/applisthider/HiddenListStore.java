package com.personal.applisthider;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Lê a lista de packages ocultos de um arquivo texto simples.
 * Formato: um packageName por linha. Linhas vazias ou iniciadas
 * com '#' são ignoradas.
 */
public final class HiddenListStore {

    public static final String LIST_PATH = "/data/local/tmp/applist-hider/hidden.list";

    private HiddenListStore() {}

    public static Set<String> load() {
        Set<String> result = new HashSet<>();
        File f = new File(LIST_PATH);
        if (!f.exists()) {
            return Collections.emptySet();
        }
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                result.add(line);
            }
        } catch (Exception ignored) {
            // Falha de leitura: trata como lista vazia (fail-open, não derruba o system_server)
        }
        return result;
    }
}
