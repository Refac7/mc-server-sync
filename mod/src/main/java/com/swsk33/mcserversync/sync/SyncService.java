package com.swsk33.mcserversync.sync;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.swsk33.mcserversync.config.SyncConfig;
import com.swsk33.mcserversync.metadata.ModMetadataResolver;
import com.swsk33.mcserversync.metadata.ModSide;
import com.swsk33.mcserversync.model.ApiResult;
import com.swsk33.mcserversync.model.ModFileInfo;
import com.swsk33.mcserversync.util.HashUtils;
import com.swsk33.mcserversync.util.ModJarUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

public class SyncService {
    private static final Logger LOGGER = LoggerFactory.getLogger("mc-server-sync");
    private static final Gson GSON = new Gson();
    private static final Type MOD_LIST_RESULT_TYPE = new TypeToken<ApiResult<List<ModFileInfo>>>() {
    }.getType();
    private static final Type NULL_RESULT_TYPE = new TypeToken<ApiResult<Object>>() {
    }.getType();

    private final HttpClient httpClient;
    private final ModMetadataResolver metadataResolver;

    public record PingResult(boolean success, long latencyMs, String message) {
    }

    public record SyncResult(
            boolean success,
            int downloadedCount,
            int skippedServerOnlyCount,
            int keptExtraCount,
            int removedCount,
            List<String> errors,
            String summary
    ) {
        public boolean requiresRestart() {
            return downloadedCount > 0 || removedCount > 0;
        }
    }

    public SyncService() {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .build();
        this.metadataResolver = new ModMetadataResolver();
    }

    public PingResult pingServer(SyncConfig config) {
        long start = System.currentTimeMillis();
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(config.getBaseUrl() + "/api/status/ping"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            long latency = System.currentTimeMillis() - start;
            if (resp.statusCode() != 200) {
                return new PingResult(false, latency, "HTTP " + resp.statusCode());
            }
            ApiResult<Object> res = GSON.fromJson(resp.body(), NULL_RESULT_TYPE);
            if (res != null && res.success) {
                return new PingResult(true, latency, "OK (" + latency + " ms)");
            }
            return new PingResult(false, latency, res != null ? res.message : "Invalid response");
        } catch (Exception e) {
            return new PingResult(false, -1, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    public SyncResult runSync(SyncConfig config, Consumer<String> progressCallback) {
        List<String> errors = new ArrayList<>();
        try {
            progress(progressCallback, "正在连接同步服务端...");
            PingResult ping = pingServer(config);
            if (!ping.success()) {
                return new SyncResult(false, 0, 0, 0, 0, List.of("无法连接服务端: " + ping.message()),
                        "连接失败: " + ping.message());
            }

            progress(progressCallback, "正在获取服务端模组列表...");
            List<ModFileInfo> serverBothRaw = fetchModList(config.getBaseUrl() + "/api/mod-info/get-all-both");
            List<ModFileInfo> targetServerMods = new ArrayList<>();
            int skippedServerOnly = 0;

            if (config.onlySyncBothSideMods && !serverBothRaw.isEmpty()) {
                skippedServerOnly += filterBothSideMods(serverBothRaw, config, progressCallback, targetServerMods);
            } else {
                targetServerMods.addAll(serverBothRaw);
            }

            if (config.fetchClientMods) {
                progress(progressCallback, "正在获取服务端额外客户端模组列表...");
                try {
                    List<ModFileInfo> clientMods = fetchModList(config.getBaseUrl() + "/api/mod-info/get-all-client");
                    if (config.onlySyncBothSideClientMods && !clientMods.isEmpty()) {
                        skippedServerOnly += filterBothSideMods(clientMods, config, progressCallback, targetServerMods);
                    } else {
                        targetServerMods.addAll(clientMods);
                    }
                } catch (Exception e) {
                    errors.add("获取服务端客户端模组列表失败: " + e.getMessage());
                }
            }

            Path modFolder = config.resolveModFolder();
            Files.createDirectories(modFolder);

            progress(progressCallback, "正在扫描本地模组目录...");
            Map<String, LocalModEntry> localBySha256 = scanLocalMods(modFolder);
            Map<String, ModFileInfo> serverBySha256 = new HashMap<>();
            for (ModFileInfo m : targetServerMods) {
                serverBySha256.putIfAbsent(m.sha256, m);
            }

            Set<String> ignored = new HashSet<>();
            if (config.ignoreFileNames != null) {
                for (String name : config.ignoreFileNames) {
                    if (name != null && !name.isBlank()) {
                        ignored.add(name.trim());
                    }
                }
            }

            List<ModFileInfo> toDownload = new ArrayList<>();
            for (ModFileInfo serverMod : serverBySha256.values()) {
                if (ignored.contains(serverMod.filename)) {
                    continue;
                }
                if (!localBySha256.containsKey(serverMod.sha256)) {
                    toDownload.add(serverMod);
                }
            }

            List<LocalModEntry> extraLocalMods = new ArrayList<>();
            for (LocalModEntry localMod : localBySha256.values()) {
                if (ignored.contains(localMod.info.filename)) {
                    continue;
                }
                if (!serverBySha256.containsKey(localMod.info.sha256)) {
                    extraLocalMods.add(localMod);
                }
            }

            int downloadedCount = 0;
            if (!toDownload.isEmpty()) {
                downloadedCount = downloadMods(config, modFolder, toDownload, errors, progressCallback);
            }

            // Collect mod IDs and normalized names of all synced mods present on disk
            // so old/duplicate versions of updated mods can be seamlessly replaced.
            Set<String> syncedModIds = new HashSet<>();
            Set<String> syncedBaseNames = new HashSet<>();
            if (config.replaceOldModVersions) {
                for (ModFileInfo serverMod : serverBySha256.values()) {
                    if (ignored.contains(serverMod.filename)) {
                        continue;
                    }
                    LocalModEntry existing = localBySha256.get(serverMod.sha256);
                    String modId = existing != null ? existing.modId : null;
                    if (modId == null) {
                        Path downloadedPath = modFolder.resolve(serverMod.filename);
                        if (Files.isRegularFile(downloadedPath)) {
                            modId = ModJarUtils.readModId(downloadedPath);
                        }
                    }
                    if (modId != null) {
                        syncedModIds.add(modId);
                    } else {
                        String baseName = ModJarUtils.normalizeBaseName(serverMod.filename);
                        if (!baseName.isEmpty()) {
                            syncedBaseNames.add(baseName);
                        }
                    }
                }
            }

            int removedCount = 0;
            int replacedOldCount = 0;
            int keptExtraCount = extraLocalMods.size();
            if (!extraLocalMods.isEmpty()) {
                for (LocalModEntry extra : extraLocalMods) {
                    boolean isOldVersion = config.replaceOldModVersions && (
                            (extra.modId != null && syncedModIds.contains(extra.modId)) ||
                            (extra.modId == null && !extra.baseName.isEmpty() && syncedBaseNames.contains(extra.baseName))
                    );
                    if (isOldVersion) {
                        progress(progressCallback, "正在清理旧版本模组: " + extra.info.filename);
                        if (removeModFile(config, modFolder, extra.info, errors)) {
                            replacedOldCount++;
                            removedCount++;
                            keptExtraCount--;
                            LOGGER.info("Replaced old/duplicate mod version: {} (modId={})", extra.info.filename, extra.modId);
                        }
                    } else if (config.removeExtraClientMods) {
                        progress(progressCallback, "正在清理客户端多余模组: " + extra.info.filename);
                        if (removeModFile(config, modFolder, extra.info, errors)) {
                            removedCount++;
                            keptExtraCount--;
                        }
                    }
                }
            }

            String summary = String.format(
                    "同步完成: 下载 %d 个, 替换旧版 %d 个, 跳过非双端 %d 个, 保留本地多余 %d 个, 移除 %d 个%s",
                    downloadedCount, replacedOldCount, skippedServerOnly, keptExtraCount, removedCount - replacedOldCount,
                    errors.isEmpty() ? "" : " (有 " + errors.size() + " 个错误)"
            );
            LOGGER.info(summary);
            progress(progressCallback, summary);
            return new SyncResult(errors.isEmpty(), downloadedCount, skippedServerOnly, keptExtraCount, removedCount, errors, summary);
        } catch (Exception e) {
            LOGGER.error("Sync failed", e);
            errors.add(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            return new SyncResult(false, 0, 0, 0, 0, errors, "同步失败: " + errors.get(0));
        }
    }

    private int filterBothSideMods(
            List<ModFileInfo> rawMods,
            SyncConfig config,
            Consumer<String> progressCallback,
            List<ModFileInfo> outTarget
    ) {
        int skipped = 0;
        progress(progressCallback, "正在通过 Modrinth / CurseForge API 识别双端模组...");
        Map<String, ModSide> sideMap = metadataResolver.resolveSides(rawMods, config);
        for (ModFileInfo mod : rawMods) {
            ModSide side = sideMap.getOrDefault(mod.sha256, ModSide.UNKNOWN);
            switch (side) {
                case BOTH_REQUIRED -> outTarget.add(mod);
                case SERVER_ONLY, CLIENT_ONLY -> {
                    skipped++;
                    LOGGER.info("Skipping non-both-side mod [{}]: {}", side, mod.filename);
                }
                case UNKNOWN -> {
                    if (config.unknownSidePolicy == SyncConfig.UnknownSidePolicy.SYNC) {
                        outTarget.add(mod);
                    } else {
                        skipped++;
                        LOGGER.info("Skipping unknown-side mod per policy: {}", mod.filename);
                    }
                }
            }
        }
        return skipped;
    }

    private List<ModFileInfo> fetchModList(String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IOException("HTTP " + resp.statusCode() + " from " + url);
        }
        ApiResult<List<ModFileInfo>> result = GSON.fromJson(resp.body(), MOD_LIST_RESULT_TYPE);
        if (result == null || !result.success) {
            throw new IOException(result != null ? result.message : "Empty response");
        }
        return result.data != null ? result.data : List.of();
    }

    private record LocalModEntry(ModFileInfo info, String modId, String baseName) {
    }

    private Map<String, LocalModEntry> scanLocalMods(Path modFolder) throws IOException {
        Map<String, LocalModEntry> map = new HashMap<>();
        try (Stream<Path> stream = Files.list(modFolder)) {
            List<Path> files = stream.filter(Files::isRegularFile).toList();
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (name.endsWith(".tmp")) {
                    continue;
                }
                try {
                    HashUtils.FileHashes hashes = HashUtils.computeAll(file);
                    ModFileInfo info = new ModFileInfo(
                            name,
                            hashes.sha256(),
                            hashes.sha1(),
                            hashes.sha512(),
                            hashes.fingerprint(),
                            Files.size(file),
                            "both"
                    );
                    String modId = ModJarUtils.readModId(file);
                    String baseName = ModJarUtils.normalizeBaseName(name);
                    map.putIfAbsent(info.sha256, new LocalModEntry(info, modId, baseName));
                } catch (Exception e) {
                    LOGGER.warn("Failed to hash local mod {}: {}", name, e.getMessage());
                }
            }
        }
        return map;
    }

    private int downloadMods(
            SyncConfig config,
            Path modFolder,
            List<ModFileInfo> toDownload,
            List<String> errors,
            Consumer<String> progressCallback
    ) {
        ExecutorService pool = Executors.newFixedThreadPool(config.fetchConcurrency);
        AtomicInteger done = new AtomicInteger(0);
        AtomicInteger success = new AtomicInteger(0);
        int total = toDownload.size();

        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (ModFileInfo mod : toDownload) {
                tasks.add(() -> {
                    try {
                        downloadSingleMod(config, modFolder, mod);
                        success.incrementAndGet();
                    } catch (Exception e) {
                        String msg = "下载 " + mod.filename + " 失败: " + e.getMessage();
                        LOGGER.error(msg, e);
                        synchronized (errors) {
                            errors.add(msg);
                        }
                    } finally {
                        int count = done.incrementAndGet();
                        progress(progressCallback, String.format("正在下载模组 (%d/%d): %s", count, total, mod.filename));
                    }
                    return null;
                });
            }
            List<Future<Void>> futures = pool.invokeAll(tasks);
            for (Future<Void> f : futures) {
                f.get();
            }
        } catch (Exception e) {
            synchronized (errors) {
                errors.add("下载任务异常: " + e.getMessage());
            }
        } finally {
            pool.shutdownNow();
        }
        return success.get();
    }

    private void downloadSingleMod(SyncConfig config, Path modFolder, ModFileInfo mod) throws IOException, InterruptedException {
        String encodedName = URLEncoder.encode(mod.filename, StandardCharsets.UTF_8).replace("+", "%20");
        String modType = (mod.type == null || mod.type.isBlank()) ? "both" : mod.type;
        String url = config.getBaseUrl() + "/api/fetch/get/" + modType + "/" + encodedName;

        Path target = modFolder.resolve(mod.filename);
        Path temp = modFolder.resolve(mod.filename + ".tmp");

        IOException lastEx = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(60))
                        .GET()
                        .build();
                HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                if (resp.statusCode() != 200) {
                    throw new IOException("HTTP " + resp.statusCode());
                }
                try (InputStream in = resp.body()) {
                    Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
                }
                String actualSha256 = HashUtils.computeSha256(temp);
                if (!actualSha256.equalsIgnoreCase(mod.sha256)) {
                    Files.deleteIfExists(temp);
                    throw new IOException("SHA-256 校验失败 (expected " + mod.sha256 + ", got " + actualSha256 + ")");
                }
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                LOGGER.info("Downloaded mod: {}", mod.filename);
                return;
            } catch (IOException e) {
                lastEx = e;
                Files.deleteIfExists(temp);
            }
        }
        if (lastEx != null) {
            throw lastEx;
        }
    }

    private boolean removeModFile(SyncConfig config, Path modFolder, ModFileInfo mod, List<String> errors) {
        Path origin = modFolder.resolve(mod.filename);
        try {
            if (config.softRemove) {
                Path backupDir = config.resolveBackupFolder();
                Files.createDirectories(backupDir);
                Files.move(origin, backupDir.resolve(mod.filename), StandardCopyOption.REPLACE_EXISTING);
                LOGGER.info("Moved extra mod {} to {}", mod.filename, backupDir);
            } else {
                Files.deleteIfExists(origin);
                LOGGER.info("Deleted extra mod {}", mod.filename);
            }
            return true;
        } catch (IOException e) {
            String msg = "移除多余模组 " + mod.filename + " 失败: " + e.getMessage();
            LOGGER.error(msg, e);
            errors.add(msg);
            return false;
        }
    }

    private static void progress(Consumer<String> cb, String message) {
        if (cb != null) {
            cb.accept(message);
        }
    }
}
