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
import java.util.Collections;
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
            List<String> addedMods,
            List<String> updatedMods,
            List<String> removedMods,
            List<String> deferredMods,
            List<String> errors,
            String summary
    ) {
        public boolean requiresRestart() {
            return downloadedCount > 0 || removedCount > 0 || (deferredMods != null && !deferredMods.isEmpty());
        }
    }

    private enum RemovalOutcome {
        REMOVED_NOW,
        DEFERRED_ON_EXIT,
        FAILED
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
                return new SyncResult(false, 0, 0, 0, 0, List.of(), List.of(), List.of(), List.of(),
                        List.of("无法连接服务端: " + ping.message()),
                        "连接失败: " + ping.message());
            }

            SyncConfig.SyncSourceMode sourceMode = config.syncSourceMode != null
                    ? config.syncSourceMode
                    : SyncConfig.SyncSourceMode.CLIENT_MODS_ONLY;
            boolean syncModsFolder = (sourceMode == SyncConfig.SyncSourceMode.MODS_ONLY
                    || sourceMode == SyncConfig.SyncSourceMode.BOTH_FOLDERS);
            boolean syncClientModsFolder = (sourceMode == SyncConfig.SyncSourceMode.CLIENT_MODS_ONLY
                    || sourceMode == SyncConfig.SyncSourceMode.BOTH_FOLDERS);

            List<ModFileInfo> targetServerMods = new ArrayList<>();
            List<String> skippedNames = new ArrayList<>();
            int skippedServerOnly = 0;

            if (syncModsFolder) {
                progress(progressCallback, "正在获取服务端 mods 模组列表...");
                List<ModFileInfo> serverBothRaw = fetchModList(config.getBaseUrl() + "/api/mod-info/get-all-both");
                if (config.onlySyncBothSideMods && !serverBothRaw.isEmpty()) {
                    skippedServerOnly += filterBothSideMods(serverBothRaw, config, progressCallback, targetServerMods, skippedNames);
                } else {
                    targetServerMods.addAll(serverBothRaw);
                }
            }

            if (syncClientModsFolder) {
                progress(progressCallback, "正在获取服务端 client-mods 模组列表...");
                try {
                    List<ModFileInfo> clientMods = fetchModList(config.getBaseUrl() + "/api/mod-info/get-all-client");
                    if (config.onlySyncBothSideClientMods && !clientMods.isEmpty()) {
                        skippedServerOnly += filterBothSideMods(clientMods, config, progressCallback, targetServerMods, skippedNames);
                    } else {
                        targetServerMods.addAll(clientMods);
                    }
                } catch (Exception e) {
                    errors.add("获取服务端 client-mods 模组列表失败: " + e.getMessage());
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

            List<String> downloadedFiles = Collections.synchronizedList(new ArrayList<>());
            int downloadedCount = 0;
            if (!toDownload.isEmpty()) {
                downloadedCount = downloadMods(config, modFolder, toDownload, downloadedFiles, errors, progressCallback);
            }

            // Collect mod IDs and normalized names of all synced mods present on disk
            // so old/duplicate versions of updated mods can be seamlessly replaced.
            Map<String, String> syncedModIdToFile = new HashMap<>();
            Map<String, String> syncedBaseNameToFile = new HashMap<>();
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
                        syncedModIdToFile.putIfAbsent(modId, serverMod.filename);
                    } else {
                        String baseName = ModJarUtils.normalizeBaseName(serverMod.filename);
                        if (!baseName.isEmpty()) {
                            syncedBaseNameToFile.putIfAbsent(baseName, serverMod.filename);
                        }
                    }
                }
            }

            int removedCount = 0;
            int keptExtraCount = extraLocalMods.size();
            List<String> updatedMods = new ArrayList<>();
            List<String> removedExtraMods = new ArrayList<>();
            List<String> deferredMods = new ArrayList<>();
            List<String> keptExtraMods = new ArrayList<>();
            Set<String> updatedNewFiles = new HashSet<>();

            if (!extraLocalMods.isEmpty()) {
                for (LocalModEntry extra : extraLocalMods) {
                    String matchedNewFile = null;
                    if (config.replaceOldModVersions) {
                        if (extra.modId != null) {
                            matchedNewFile = syncedModIdToFile.get(extra.modId);
                        } else if (!extra.baseName.isEmpty()) {
                            matchedNewFile = syncedBaseNameToFile.get(extra.baseName);
                        }
                    }
                    if (matchedNewFile != null) {
                        progress(progressCallback, "正在清理旧版本模组: " + extra.info.filename);
                        RemovalOutcome outcome = removeModFile(config, modFolder, extra.info);
                        if (outcome == RemovalOutcome.REMOVED_NOW) {
                            removedCount++;
                            keptExtraCount--;
                            updatedMods.add(extra.info.filename + " -> " + matchedNewFile);
                            updatedNewFiles.add(matchedNewFile);
                        } else if (outcome == RemovalOutcome.DEFERRED_ON_EXIT) {
                            keptExtraCount--;
                            updatedMods.add(extra.info.filename + " -> " + matchedNewFile + " (退出后清理)");
                            updatedNewFiles.add(matchedNewFile);
                            deferredMods.add(extra.info.filename);
                        }
                    } else if (config.removeExtraClientMods) {
                        progress(progressCallback, "正在清理客户端多余模组: " + extra.info.filename);
                        RemovalOutcome outcome = removeModFile(config, modFolder, extra.info);
                        if (outcome == RemovalOutcome.REMOVED_NOW) {
                            removedCount++;
                            keptExtraCount--;
                            removedExtraMods.add(extra.info.filename);
                        } else if (outcome == RemovalOutcome.DEFERRED_ON_EXIT) {
                            keptExtraCount--;
                            deferredMods.add(extra.info.filename);
                        }
                    } else {
                        keptExtraMods.add(extra.info.filename);
                    }
                }
            }

            List<String> addedMods = new ArrayList<>();
            for (String f : downloadedFiles) {
                if (!updatedNewFiles.contains(f)) {
                    addedMods.add(f);
                }
            }

            String summary = String.format(
                    "同步完成: 新增 %d 个, 更新 %d 个, 跳过非双端 %d 个, 保留本地多余 %d 个, 移除 %d 个%s%s",
                    addedMods.size(), updatedMods.size(), skippedServerOnly, keptExtraCount, removedExtraMods.size(),
                    deferredMods.isEmpty() ? "" : ", 退出后清理 " + deferredMods.size() + " 个",
                    errors.isEmpty() ? "" : " (有 " + errors.size() + " 个错误)"
            );
            logDetailedReport(config, addedMods, updatedMods, skippedNames, keptExtraMods, removedExtraMods, deferredMods, errors, summary);
            progress(progressCallback, summary);
            return new SyncResult(
                    errors.isEmpty(),
                    downloadedCount,
                    skippedServerOnly,
                    keptExtraCount,
                    removedCount,
                    addedMods,
                    updatedMods,
                    removedExtraMods,
                    deferredMods,
                    errors,
                    summary
            );
        } catch (Exception e) {
            LOGGER.error("Sync failed", e);
            errors.add(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            return new SyncResult(false, 0, 0, 0, 0, List.of(), List.of(), List.of(), List.of(), errors, "同步失败: " + errors.get(0));
        }
    }

    private void logDetailedReport(
            SyncConfig config,
            List<String> addedMods,
            List<String> updatedMods,
            List<String> skippedNames,
            List<String> keptExtraMods,
            List<String> removedExtraMods,
            List<String> deferredMods,
            List<String> errors,
            String summary
    ) {
        LOGGER.info("========== 模组同步详细报告 ==========");
        LOGGER.info("服务端: {} | 本地目录: {}", config.getBaseUrl(), config.resolveModFolder());
        LOGGER.info("新增模组 ({}): {}", addedMods.size(), addedMods.isEmpty() ? "无" : String.join(", ", addedMods));
        LOGGER.info("更新模组 ({}): {}", updatedMods.size(), updatedMods.isEmpty() ? "无" : String.join(", ", updatedMods));
        LOGGER.info("跳过非双端 ({}): {}", skippedNames.size(), skippedNames.isEmpty() ? "无" : String.join(", ", skippedNames));
        LOGGER.info("保留本地多余 ({}): {}", keptExtraMods.size(), keptExtraMods.isEmpty() ? "无" : String.join(", ", keptExtraMods));
        LOGGER.info("移除本地多余 ({}): {}", removedExtraMods.size(), removedExtraMods.isEmpty() ? "无" : String.join(", ", removedExtraMods));
        if (!deferredMods.isEmpty()) {
            LOGGER.info("退出后自动清理 ({}): {}", deferredMods.size(), String.join(", ", deferredMods));
        }
        if (!errors.isEmpty()) {
            LOGGER.warn("同步错误 ({}): {}", errors.size(), String.join(" | ", errors));
        }
        LOGGER.info("总结: {}", summary);
        LOGGER.info("======================================");
    }

    private int filterBothSideMods(
            List<ModFileInfo> rawMods,
            SyncConfig config,
            Consumer<String> progressCallback,
            List<ModFileInfo> outTarget,
            List<String> outSkippedNames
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
                    outSkippedNames.add(mod.filename + " [" + side + "]");
                }
                case UNKNOWN -> {
                    if (config.unknownSidePolicy == SyncConfig.UnknownSidePolicy.SYNC) {
                        outTarget.add(mod);
                    } else {
                        skipped++;
                        outSkippedNames.add(mod.filename + " [UNKNOWN]");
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
            List<String> downloadedFiles,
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
                        downloadedFiles.add(mod.filename);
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

    private RemovalOutcome removeModFile(SyncConfig config, Path modFolder, ModFileInfo mod) {
        Path origin = modFolder.resolve(mod.filename);
        Path backupDest = config.softRemove ? config.resolveBackupFolder().resolve(mod.filename) : null;
        try {
            if (config.softRemove) {
                Path backupDir = config.resolveBackupFolder();
                Files.createDirectories(backupDir);
                Files.move(origin, backupDest, StandardCopyOption.REPLACE_EXISTING);
                LOGGER.info("Moved extra mod {} to {}", mod.filename, backupDir);
            } else {
                Files.deleteIfExists(origin);
                LOGGER.info("Deleted extra mod {}", mod.filename);
            }
            return RemovalOutcome.REMOVED_NOW;
        } catch (IOException e) {
            PendingRemovalManager.queueRemoval(origin, backupDest, config.softRemove);
            LOGGER.info("Mod {} is locked by the running game ({}); scheduled for automatic cleanup on exit.",
                    mod.filename, e.getMessage());
            return RemovalOutcome.DEFERRED_ON_EXIT;
        }
    }

    private static void progress(Consumer<String> cb, String message) {
        if (cb != null) {
            cb.accept(message);
        }
    }
}
