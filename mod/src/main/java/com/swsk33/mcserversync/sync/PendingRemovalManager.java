package com.swsk33.mcserversync.sync;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Handles deferred removal/backup of mod JARs that are locked by the running JVM (e.g. on Windows).
 * Queued files are moved/deleted by a detached OS helper process as soon as the Minecraft JVM exits.
 */
public final class PendingRemovalManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("mc-server-sync");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path PENDING_PATH = FabricLoader.getInstance().getConfigDir()
            .resolve("mc-server-sync-pending-removals.json");
    private static final Type LIST_TYPE = new TypeToken<List<PendingEntry>>() {
    }.getType();

    private static final Map<String, PendingEntry> QUEUE = new LinkedHashMap<>();
    private static final AtomicBoolean HOOK_REGISTERED = new AtomicBoolean(false);

    public static class PendingEntry {
        public String origin;
        public String destination;
        public boolean softRemove;

        public PendingEntry() {
        }

        public PendingEntry(String origin, String destination, boolean softRemove) {
            this.origin = origin;
            this.destination = destination;
            this.softRemove = softRemove;
        }
    }

    private PendingRemovalManager() {
    }

    public static synchronized void queueRemoval(Path origin, Path destination, boolean softRemove) {
        loadQueueIfEmpty();
        String key = origin.toAbsolutePath().normalize().toString();
        QUEUE.put(key, new PendingEntry(
                key,
                destination != null ? destination.toAbsolutePath().normalize().toString() : "",
                softRemove
        ));
        saveQueue();
        ensureShutdownHook();
    }

    public static synchronized void processPendingNow() {
        loadQueueIfEmpty();
        if (QUEUE.isEmpty()) {
            return;
        }
        List<String> completed = new ArrayList<>();
        for (Map.Entry<String, PendingEntry> entry : QUEUE.entrySet()) {
            PendingEntry item = entry.getValue();
            if (tryExecuteRemoval(item)) {
                completed.add(entry.getKey());
            }
        }
        for (String key : completed) {
            QUEUE.remove(key);
        }
        saveQueue();
        if (!QUEUE.isEmpty()) {
            ensureShutdownHook();
        }
    }

    private static boolean tryExecuteRemoval(PendingEntry item) {
        try {
            Path origin = Path.of(item.origin);
            if (!Files.exists(origin)) {
                return true;
            }
            if (item.softRemove && item.destination != null && !item.destination.isBlank()) {
                Path dest = Path.of(item.destination);
                if (dest.getParent() != null) {
                    Files.createDirectories(dest.getParent());
                }
                Files.move(origin, dest, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.deleteIfExists(origin);
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void ensureShutdownHook() {
        if (HOOK_REGISTERED.compareAndSet(false, true)) {
            Runtime.getRuntime().addShutdownHook(new Thread(PendingRemovalManager::onJvmShutdown, "mc-server-sync-cleanup"));
        }
    }

    private static void onJvmShutdown() {
        List<PendingEntry> remaining;
        synchronized (PendingRemovalManager.class) {
            if (QUEUE.isEmpty()) {
                return;
            }
            remaining = new ArrayList<>(QUEUE.values());
        }
        long pid = ProcessHandle.current().pid();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            if (os.contains("win")) {
                spawnWindowsCleanup(pid, remaining);
            } else {
                spawnUnixCleanup(pid, remaining);
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to spawn deferred mod cleanup process: {}", e.getMessage());
        }
    }

    private static void spawnWindowsCleanup(long pid, List<PendingEntry> entries) throws IOException {
        StringBuilder ps = new StringBuilder();
        ps.append("try { Wait-Process -Id ").append(pid).append(" -Timeout 30 -ErrorAction SilentlyContinue } catch {}\n");
        ps.append("Start-Sleep -Milliseconds 300\n");
        for (PendingEntry item : entries) {
            String orig = escapePsSingleQuoted(item.origin);
            ps.append("if (Test-Path -LiteralPath '").append(orig).append("') {\n");
            if (item.softRemove && item.destination != null && !item.destination.isBlank()) {
                String dest = escapePsSingleQuoted(item.destination);
                Path destParent = Path.of(item.destination).getParent();
                if (destParent != null) {
                    ps.append("  New-Item -ItemType Directory -Force -Path '")
                            .append(escapePsSingleQuoted(destParent.toString())).append("' | Out-Null\n");
                }
                ps.append("  Move-Item -LiteralPath '").append(orig).append("' -Destination '")
                        .append(dest).append("' -Force -ErrorAction SilentlyContinue\n");
            } else {
                ps.append("  Remove-Item -LiteralPath '").append(orig)
                        .append("' -Force -ErrorAction SilentlyContinue\n");
            }
            ps.append("}\n");
        }
        ps.append("Remove-Item -LiteralPath '").append(escapePsSingleQuoted(PENDING_PATH.toAbsolutePath().toString()))
                .append("' -Force -ErrorAction SilentlyContinue\n");

        byte[] utf16le = ps.toString().getBytes(StandardCharsets.UTF_16LE);
        String encoded = Base64.getEncoder().encodeToString(utf16le);

        new ProcessBuilder(
                "powershell.exe",
                "-NoProfile",
                "-NonInteractive",
                "-WindowStyle", "Hidden",
                "-EncodedCommand", encoded
        ).start();
    }

    private static void spawnUnixCleanup(long pid, List<PendingEntry> entries) throws IOException {
        StringBuilder sh = new StringBuilder();
        sh.append("while kill -0 ").append(pid).append(" 2>/dev/null; do sleep 0.2; done; ");
        for (PendingEntry item : entries) {
            String orig = escapeShellSingleQuoted(item.origin);
            if (item.softRemove && item.destination != null && !item.destination.isBlank()) {
                String dest = escapeShellSingleQuoted(item.destination);
                Path destParent = Path.of(item.destination).getParent();
                if (destParent != null) {
                    sh.append("mkdir -p '").append(escapeShellSingleQuoted(destParent.toString())).append("' && ");
                }
                sh.append("mv -f '").append(orig).append("' '").append(dest).append("'; ");
            } else {
                sh.append("rm -f '").append(orig).append("'; ");
            }
        }
        sh.append("rm -f '").append(escapeShellSingleQuoted(PENDING_PATH.toAbsolutePath().toString())).append("'");
        new ProcessBuilder("sh", "-c", sh.toString()).start();
    }

    private static String escapePsSingleQuoted(String s) {
        return s.replace("'", "''");
    }

    private static String escapeShellSingleQuoted(String s) {
        return s.replace("'", "'\"'\"'");
    }

    private static void loadQueueIfEmpty() {
        if (!QUEUE.isEmpty() || !Files.exists(PENDING_PATH)) {
            return;
        }
        try {
            String json = Files.readString(PENDING_PATH, StandardCharsets.UTF_8);
            List<PendingEntry> loaded = GSON.fromJson(json, LIST_TYPE);
            if (loaded != null) {
                for (PendingEntry item : loaded) {
                    if (item != null && item.origin != null && !item.origin.isBlank()) {
                        QUEUE.put(item.origin, item);
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to load pending removals: {}", e.getMessage());
        }
    }

    private static void saveQueue() {
        try {
            if (QUEUE.isEmpty()) {
                Files.deleteIfExists(PENDING_PATH);
                return;
            }
            Files.createDirectories(PENDING_PATH.getParent());
            Files.writeString(PENDING_PATH, GSON.toJson(new ArrayList<>(QUEUE.values())), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.warn("Failed to save pending removals: {}", e.getMessage());
        }
    }
}
