package com.personal.applisthider;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import android.util.Log;

/**
 * Reads the hidden package list and records enough diagnostics to distinguish
 * a missing file, an unreadable file, and a successful (possibly empty) read.
 *
 * O arquivo vive em /data/system, que é 0700 system:system. O hook dentro do
 * system_server roda como system/root e lê direto sem problema. Mas a
 * MainActivity roda como um app comum, sem permissão pra acessar esse caminho
 * — nesse caso cai no fallback via `su` (o device é rooted).
 *
 * `live` é a última cópia lida com sucesso. Uma falha de leitura nunca a
 * substitui por uma lista vazia: somente uma leitura bem-sucedida, inclusive
 * quando o arquivo está intencionalmente vazio, atualiza o estado ativo.
 * HiddenListWatcher chama reload() quando o arquivo muda.
 */
public final class HiddenListStore {

    public static final String LIST_PATH = "/data/system/applist-hider/hidden.list";

    public static volatile Set<String> live = Collections.emptySet();

    /** True only while the most recent system_server reload completed successfully. */
    private static volatile boolean available;

    public static boolean isAvailable() { return available; }

    /** Injection-only test seam; never called by production enforcement paths. */
    static void setAvailableForTest(boolean value) { available = value; }

    private HiddenListStore() {}

    private static final class LoadResult {
        final Set<String> packages;
        final boolean success;

        LoadResult(Set<String> packages, boolean success) {
            this.packages = packages;
            this.success = success;
        }
    }

    public static Set<String> load() {
        return load("Activity");
    }

    /**
     * Re-reads the file. The active list changes only after a successful read.
     * A successfully read empty file is valid and intentionally clears the list.
     */
    private static final int MAX_RELOAD_ATTEMPTS = 3;
    private static final long RELOAD_RETRY_DELAY_MS = 500;

    /**
     * Loads the list with a small bounded retry window for transient boot-time
     * filesystem/SELinux races. A failed attempt never replaces the last
     * known-good list, and the required HiddenList status group remains failed
     * until a complete read succeeds.
     *
     * @return true only when this invocation completed a successful read.
     */
    public static boolean reload(String caller) {
        return reload(caller, 0);
    }

    /**
     * Optional boot self-test. A root-created one-shot marker requests this
     * test; simulated failures never touch the real hidden-list file.
     */
    public static void runBootRetrySelfTestIfRequested(boolean initialLoadSucceeded) {
        File marker = new File("/data/system/applist-hider/reload-test.once");
        if (!marker.isFile()) return;
        if (!initialLoadSucceeded) {
            log("system_server", "[ReloadSelfTest] skipped: initial real list load failed; marker retained");
            return;
        }
        if (!marker.delete()) {
            log("system_server", "[ReloadSelfTest] skipped: could not consume one-shot marker");
            return;
        }

        Set<String> baseline = new HashSet<>(live);
        log("system_server", "[ReloadSelfTest] START; real hidden.list will not be modified");

        boolean retryPassed = reload("self-test-retry", 2) && live.equals(baseline);
        log("system_server", "[ReloadSelfTest] retry-on-third-attempt="
                + (retryPassed ? "PASS" : "FAIL"));

        boolean preserved = !reload("self-test-persistent-failure", 3)
                && live.equals(baseline);
        log("system_server", "[ReloadSelfTest] preserve-last-known-good="
                + (preserved ? "PASS" : "FAIL"));

        boolean recovered = reload("self-test-recovery", 0) && live.equals(baseline);
        log("system_server", "[ReloadSelfTest] recovery-after-failure="
                + (recovered ? "PASS" : "FAIL"));

        boolean passed = retryPassed && preserved && recovered;
        if (passed) {
            log("system_server", "[ReloadSelfTest] RESULT=PASS");
        } else {
            Log.e("AppListHider", "[system_server] [ReloadSelfTest] RESULT=FAIL"
                    + " retry=" + retryPassed + " preserve=" + preserved
                    + " recovery=" + recovered);
        }
    }

    private static boolean reload(String caller, int simulatedFailures) {
        for (int attempt = 1; attempt <= MAX_RELOAD_ATTEMPTS; attempt++) {
            LoadResult result;
            if (attempt <= simulatedFailures) {
                log(caller, "SIMULATED read failure on attempt " + attempt
                        + "/" + MAX_RELOAD_ATTEMPTS);
                result = new LoadResult(Collections.<String>emptySet(), false);
            } else {
                result = readList(caller);
            }
            if (result.success) {
                live = result.packages;
                available = true;
                String detail = "loaded " + live.size() + " package(s)"
                        + " (attempt " + attempt + "/" + MAX_RELOAD_ATTEMPTS + ")";
                log(caller, "active hidden list updated: " + detail);
                HookStatusStore.record("HiddenList", true, detail);
                return true;
            }

            if (attempt < MAX_RELOAD_ATTEMPTS) {
                log(caller, "hidden-list read failed on attempt " + attempt
                        + "/" + MAX_RELOAD_ATTEMPTS + "; retrying in "
                        + RELOAD_RETRY_DELAY_MS + " ms");
                try {
                    Thread.sleep(RELOAD_RETRY_DELAY_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    Log.e("AppListHider", "[" + caller
                            + "] hidden-list retry interrupted", interrupted);
                    break;
                }
            }
        }

        available = false;
        String detail = "read failed after " + MAX_RELOAD_ATTEMPTS
                + " attempts; retaining last known-good list ("
                + live.size() + " package(s))";
        Log.e("AppListHider", "[" + caller + "] " + detail);
        HookStatusStore.record("HiddenList", false, detail);
        return false;
    }

    /**
     * Creates the directory and the list file if either is missing, so a
     * fresh install/boot doesn't need a manual `su -c "mkdir/touch ..."`
     * step before the module has anything to watch or read. No-op if the
     * path already exists (file or directory) — never truncates or touches
     * an existing hidden.list.
     *
     * Called from HiderModule.handleLoadPackage, which runs inside
     * system_server (uid system) — the same privilege level that already
     * reads/writes under /data/system directly, so no `su` fallback is
     * needed here (unlike load(), which also runs from the unprivileged
     * Activity).
     *
     * Permissions are set explicitly rather than relying on whatever the
     * process's open/mkdir default umask happens to be: directory 0700
     * (owner rwx, so only this uid can list/traverse it — matches
     * /data/system's own mode), file 0600 (owner rw, no execute, no access
     * for group/other).
     */
    public static void ensureFileExists(String caller) {
        File file = new File(LIST_PATH);
        File dir = file.getParentFile();

        try {
            if (dir != null && !dir.exists()) {
                if (dir.mkdirs()) {
                    chmodOwnerOnly(dir, true);
                    log(caller, "created directory " + dir.getAbsolutePath());
                } else {
                    Log.e("AppListHider", "[" + caller + "] failed to create directory "
                            + dir.getAbsolutePath());
                    return;
                }
            }

            if (!file.exists()) {
                try (FileWriter writer = new FileWriter(file)) {
                    writer.write("# applist-hider hidden package list\n"
                            + "# one package name per line; lines starting with # are ignored\n");
                }
                chmodOwnerOnly(file, false);
                log(caller, "created " + file.getAbsolutePath());
            }
        } catch (Throwable error) {
            Log.e("AppListHider", "[" + caller + "] ensureFileExists failed: "
                    + error.getClass().getName() + ": "
                    + String.valueOf(error.getMessage()), error);
        }
    }

    private static void chmodOwnerOnly(File target, boolean executable) {
        target.setReadable(false, false);
        target.setWritable(false, false);
        target.setExecutable(false, false);
        target.setReadable(true, true);
        target.setWritable(true, true);
        if (executable) target.setExecutable(true, true);
    }

    /**
     * Compatibility accessor used by MainActivity. On failure it returns the
     * last known-good list rather than presenting a transient failure as empty.
     */
    public static Set<String> load(String caller) {
        LoadResult result = readList(caller);
        return result.success ? result.packages : live;
    }

    /**
     * Returns success=false on every I/O or command failure. A non-null empty
     * set is therefore distinguishable from a failed read.
     */
    private static LoadResult readList(String caller) {
        File file = new File(LIST_PATH);

        boolean exists = file.exists();
        boolean isFile = file.isFile();
        boolean canRead = file.canRead();
        long length = file.length();

        log(caller, "list access: path=" + file.getAbsolutePath()
                + ", exists=" + exists
                + ", isFile=" + isFile
                + ", canRead=" + canRead
                + ", length=" + length);

        if (canRead) {
            try {
                Set<String> result = new HashSet<>();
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
                return new LoadResult(result, true);
            } catch (Throwable error) {
                Log.e("AppListHider", "[" + caller + "] direct list read failed: "
                        + error.getClass().getName() + ": "
                        + String.valueOf(error.getMessage()), error);
                // Try the privileged fallback before declaring the read failed.
            }
        }

        // Sem permissão direta (processo sem privilégio, ex.: a Activity) —
        // tenta ler via su. Exit code diferente de zero significa falha, não
        // uma lista vazia válida.
        Process process = null;
        try {
            process = new ProcessBuilder("su", "-c", "cat " + LIST_PATH)
                    .redirectErrorStream(true)
                    .start();

            final Process readerProcess = process;
            final Set<String> result = Collections.synchronizedSet(new HashSet<String>());
            final AtomicReference<Throwable> readError = new AtomicReference<>();
            final int[] lineCount = {0};

            // Drain the pipe independently so waitFor(timeout) can enforce a
            // deadline even if su stalls before closing stdout.
            Thread readerThread = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(readerProcess.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        lineCount[0]++;
                        line = line.trim();
                        if (line.isEmpty() || line.startsWith("#")) continue;
                        result.add(line);
                    }
                } catch (Throwable error) {
                    readError.set(error);
                }
            }, "AppListHider-list-reader");
            readerThread.setDaemon(true);
            readerThread.start();

            final long timeoutSeconds = 5;
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                Log.e("AppListHider", "[" + caller
                        + "] su list read timed out after " + timeoutSeconds + " seconds");
                process.destroyForcibly();
                try {
                    process.getInputStream().close();
                    readerThread.join(500);
                } catch (Throwable ignored) {
                    // The timeout is already a failed read; keep the last good list.
                }
                return new LoadResult(Collections.<String>emptySet(), false);
            }

            readerThread.join(1000);
            if (readerThread.isAlive()) {
                try {
                    process.getInputStream().close();
                    readerThread.join(500);
                } catch (Throwable ignored) {
                    // Handled as a failed read below.
                }
            }
            if (readerThread.isAlive()) {
                Log.e("AppListHider", "[" + caller
                        + "] su output reader did not finish");
                return new LoadResult(Collections.<String>emptySet(), false);
            }

            Throwable streamError = readError.get();
            if (streamError != null) {
                Log.e("AppListHider", "[" + caller + "] su output read failed: "
                        + streamError.getClass().getName() + ": "
                        + String.valueOf(streamError.getMessage()), streamError);
                return new LoadResult(Collections.<String>emptySet(), false);
            }

            int exitCode = process.exitValue();
            if (exitCode != 0) {
                Log.e("AppListHider", "[" + caller
                        + "] su list read failed with exit code " + exitCode);
                return new LoadResult(Collections.<String>emptySet(), false);
            }

            log(caller, "list read via su successfully: lines=" + lineCount[0]
                    + ", packages=" + result.size());
            return new LoadResult(new HashSet<>(result), true);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            if (process != null) process.destroyForcibly();
            Log.e("AppListHider", "[" + caller + "] su read interrupted", error);
            return new LoadResult(Collections.<String>emptySet(), false);
        } catch (Throwable error) {
            if (process != null) process.destroyForcibly();
            Log.e("AppListHider", "[" + caller + "] su read failed: "
                    + error.getClass().getName() + ": "
                    + String.valueOf(error.getMessage()), error);
            return new LoadResult(Collections.<String>emptySet(), false);
        }
    }

    private static void log(String caller, String message) {
        Log.i("AppListHider", "[" + caller + "] " + message);
    }
}
