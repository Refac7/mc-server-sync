package com.swsk33.mcserversync.metadata;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import com.swsk33.mcserversync.config.SyncConfig;
import com.swsk33.mcserversync.model.ModFileInfo;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public class ModMetadataResolver {
    private static final Logger LOGGER = LoggerFactory.getLogger("mc-server-sync");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String MODRINTH_API = "https://api.modrinth.com/v2";
    private static final String CURSEFORGE_API = "https://api.curseforge.com/v1";
    private static final String USER_AGENT = "mc-server-sync/2.0.0 (Minecraft 26.3 Fabric Mod)";
    private static final long UNKNOWN_CACHE_TTL_MS = 24L * 60 * 60 * 1000;
    private static final Pattern VERSION_SUFFIX_PATTERN = Pattern.compile(
            "(?i)(-[vV]?\\d+.*|\\+mc.*|_\\d+.*|\\.(jar|zip))$"
    );

    private final HttpClient httpClient;
    private final Path cachePath;
    private final Map<String, CacheEntry> cache = new HashMap<>();

    public static class CacheEntry {
        public String side;
        public String source;
        public long timestamp;

        public CacheEntry() {
        }

        public CacheEntry(ModSide side, String source) {
            this.side = side.name();
            this.source = source;
            this.timestamp = System.currentTimeMillis();
        }
    }

    public ModMetadataResolver() {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.cachePath = FabricLoader.getInstance().getConfigDir().resolve("mc-server-sync-cache.json");
        loadCache();
    }

    public synchronized Map<String, ModSide> resolveSides(List<ModFileInfo> mods, SyncConfig config) {
        Map<String, ModSide> result = new HashMap<>();
        List<ModFileInfo> unresolved = new ArrayList<>();
        long now = System.currentTimeMillis();
        int cacheHits = 0;

        for (ModFileInfo mod : mods) {
            CacheEntry cached = cache.get(mod.sha256);
            if (cached != null) {
                try {
                    ModSide side = ModSide.valueOf(cached.side);
                    boolean validUnknown = (side == ModSide.UNKNOWN) && (now - cached.timestamp < UNKNOWN_CACHE_TTL_MS);
                    if (side != ModSide.UNKNOWN || validUnknown) {
                        result.put(mod.sha256, side);
                        cacheHits++;
                        continue;
                    }
                } catch (IllegalArgumentException ignored) {
                }
            }
            unresolved.add(mod);
        }

        LOGGER.info("Mod side cache: {} hit(s), {} remote lookup(s)", cacheHits, unresolved.size());
        if (unresolved.isEmpty()) {
            return result;
        }

        boolean modrinthFirst = config.apiPriority != SyncConfig.ApiPriority.CURSEFORGE_FIRST;
        if (modrinthFirst) {
            resolveWithModrinth(unresolved, result);
            List<ModFileInfo> remaining = filterUnresolved(unresolved, result);
            if (!remaining.isEmpty()) {
                resolveWithCurseForge(remaining, config.curseForgeApiKey, result);
            }
        } else {
            resolveWithCurseForge(unresolved, config.curseForgeApiKey, result);
            List<ModFileInfo> remaining = filterUnresolved(unresolved, result);
            if (!remaining.isEmpty()) {
                resolveWithModrinth(remaining, result);
            }
        }

        for (ModFileInfo mod : unresolved) {
            if (!result.containsKey(mod.sha256)) {
                result.put(mod.sha256, ModSide.UNKNOWN);
                cache.put(mod.sha256, new CacheEntry(ModSide.UNKNOWN, "unresolved-ttl-24h"));
            }
        }

        saveCache();
        return result;
    }

    private List<ModFileInfo> filterUnresolved(List<ModFileInfo> mods, Map<String, ModSide> resolved) {
        List<ModFileInfo> remaining = new ArrayList<>();
        for (ModFileInfo mod : mods) {
            ModSide side = resolved.get(mod.sha256);
            if (side == null || side == ModSide.UNKNOWN) {
                remaining.add(mod);
            }
        }
        return remaining;
    }

    private void resolveWithModrinth(List<ModFileInfo> mods, Map<String, ModSide> result) {
        // 1. Batch lookup by SHA-512 (preferred) or SHA-1
        Map<String, ModFileInfo> bySha512 = new HashMap<>();
        Map<String, ModFileInfo> bySha1 = new HashMap<>();
        for (ModFileInfo mod : mods) {
            if (mod.sha512 != null && !mod.sha512.isBlank()) {
                bySha512.put(mod.sha512.toLowerCase(), mod);
            } else if (mod.sha1 != null && !mod.sha1.isBlank()) {
                bySha1.put(mod.sha1.toLowerCase(), mod);
            }
        }

        if (!bySha512.isEmpty()) {
            queryModrinthBatchHashes(bySha512, "sha512", result);
        }
        if (!bySha1.isEmpty()) {
            queryModrinthBatchHashes(bySha1, "sha1", result);
        }

        // 2. Fallback: Modrinth name search for any remaining mods (e.g. older server without sha1/sha512)
        for (ModFileInfo mod : mods) {
            if (result.containsKey(mod.sha256) && result.get(mod.sha256) != ModSide.UNKNOWN) {
                continue;
            }
            ModSide side = searchModrinthByName(mod.filename);
            if (side != ModSide.UNKNOWN) {
                result.put(mod.sha256, side);
                cache.put(mod.sha256, new CacheEntry(side, "modrinth-search"));
            }
        }
    }

    private void queryModrinthBatchHashes(Map<String, ModFileInfo> hashToMod, String algorithm, Map<String, ModSide> result) {
        try {
            JsonObject body = new JsonObject();
            JsonArray hashesArr = new JsonArray();
            for (String h : hashToMod.keySet()) {
                hashesArr.add(h);
            }
            body.add("hashes", hashesArr);
            body.addProperty("algorithm", algorithm);

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(MODRINTH_API + "/version_files"))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", USER_AGENT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)))
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                LOGGER.warn("Modrinth version_files returned HTTP {}", resp.statusCode());
                return;
            }

            JsonObject versionsMap = JsonParser.parseString(resp.body()).getAsJsonObject();
            Map<String, List<ModFileInfo>> projectToMods = new HashMap<>();
            for (Map.Entry<String, JsonElement> entry : versionsMap.entrySet()) {
                ModFileInfo mod = hashToMod.get(entry.getKey().toLowerCase());
                if (mod == null || !entry.getValue().isJsonObject()) {
                    continue;
                }
                JsonObject versionObj = entry.getValue().getAsJsonObject();
                if (versionObj.has("project_id")) {
                    String projectId = versionObj.get("project_id").getAsString();
                    projectToMods.computeIfAbsent(projectId, k -> new ArrayList<>()).add(mod);
                }
            }

            if (projectToMods.isEmpty()) {
                return;
            }

            // Batch fetch projects
            JsonArray idsArray = new JsonArray();
            for (String pid : projectToMods.keySet()) {
                idsArray.add(pid);
            }
            String encodedIds = URLEncoder.encode(GSON.toJson(idsArray), StandardCharsets.UTF_8);
            HttpRequest projReq = HttpRequest.newBuilder()
                    .uri(URI.create(MODRINTH_API + "/projects?ids=" + encodedIds))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", USER_AGENT)
                    .GET()
                    .build();

            HttpResponse<String> projResp = httpClient.send(projReq, HttpResponse.BodyHandlers.ofString());
            if (projResp.statusCode() != 200) {
                LOGGER.warn("Modrinth projects returned HTTP {}", projResp.statusCode());
                return;
            }

            JsonArray projects = JsonParser.parseString(projResp.body()).getAsJsonArray();
            for (JsonElement elem : projects) {
                if (!elem.isJsonObject()) {
                    continue;
                }
                JsonObject proj = elem.getAsJsonObject();
                String id = proj.has("id") ? proj.get("id").getAsString() : null;
                if (id == null) {
                    continue;
                }
                String clientSide = proj.has("client_side") ? proj.get("client_side").getAsString() : "";
                String serverSide = proj.has("server_side") ? proj.get("server_side").getAsString() : "";
                ModSide side = interpretModrinthSides(clientSide, serverSide);
                List<ModFileInfo> matchedMods = projectToMods.get(id);
                if (matchedMods != null && side != ModSide.UNKNOWN) {
                    for (ModFileInfo m : matchedMods) {
                        result.put(m.sha256, side);
                        cache.put(m.sha256, new CacheEntry(side, "modrinth-hash"));
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Modrinth batch query failed: {}", e.getMessage());
        }
    }

    private ModSide searchModrinthByName(String filename) {
        String cleanName = cleanModFilename(filename);
        if (cleanName.isBlank()) {
            return ModSide.UNKNOWN;
        }
        try {
            String query = URLEncoder.encode(cleanName, StandardCharsets.UTF_8);
            String facets = URLEncoder.encode("[[\"project_type:mod\"]]", StandardCharsets.UTF_8);
            String url = MODRINTH_API + "/search?query=" + query + "&limit=3&facets=" + facets;
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", USER_AGENT)
                    .GET()
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return ModSide.UNKNOWN;
            }
            JsonObject root = JsonParser.parseString(resp.body()).getAsJsonObject();
            if (!root.has("hits") || !root.get("hits").isJsonArray()) {
                return ModSide.UNKNOWN;
            }
            JsonArray hits = root.getAsJsonArray("hits");
            if (hits.isEmpty()) {
                return ModSide.UNKNOWN;
            }
            JsonObject topHit = hits.get(0).getAsJsonObject();
            String clientSide = topHit.has("client_side") ? topHit.get("client_side").getAsString() : "";
            String serverSide = topHit.has("server_side") ? topHit.get("server_side").getAsString() : "";
            return interpretModrinthSides(clientSide, serverSide);
        } catch (Exception e) {
            LOGGER.debug("Modrinth search fallback failed for {}: {}", filename, e.getMessage());
            return ModSide.UNKNOWN;
        }
    }

    public static ModSide interpretModrinthSides(String clientSide, String serverSide) {
        if (clientSide == null || serverSide == null || clientSide.isEmpty() || serverSide.isEmpty()) {
            return ModSide.UNKNOWN;
        }
        if ("required".equalsIgnoreCase(clientSide) && !"unsupported".equalsIgnoreCase(serverSide)) {
            return ModSide.BOTH_REQUIRED;
        }
        if ("required".equalsIgnoreCase(clientSide) && "unsupported".equalsIgnoreCase(serverSide)) {
            return ModSide.CLIENT_ONLY;
        }
        if ("unsupported".equalsIgnoreCase(clientSide) || "optional".equalsIgnoreCase(clientSide)) {
            return ModSide.SERVER_ONLY;
        }
        return ModSide.UNKNOWN;
    }

    private void resolveWithCurseForge(List<ModFileInfo> mods, String apiKey, Map<String, ModSide> result) {
        if (apiKey == null || apiKey.isBlank()) {
            LOGGER.info("CurseForge API key is not configured; skipping CurseForge fallback.");
            return;
        }

        // 1. Batch fingerprint lookup
        Map<Long, ModFileInfo> fpToMod = new HashMap<>();
        for (ModFileInfo mod : mods) {
            if (mod.fingerprint > 0) {
                fpToMod.put(mod.fingerprint, mod);
            }
        }

        if (!fpToMod.isEmpty()) {
            try {
                JsonObject body = new JsonObject();
                JsonArray fpArr = new JsonArray();
                for (Long fp : fpToMod.keySet()) {
                    fpArr.add(fp);
                }
                body.add("fingerprints", fpArr);

                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(CURSEFORGE_API + "/fingerprints/432"))
                        .timeout(Duration.ofSeconds(15))
                        .header("User-Agent", USER_AGENT)
                        .header("Accept", "application/json")
                        .header("Content-Type", "application/json")
                        .header("x-api-key", apiKey.trim())
                        .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)))
                        .build();

                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    JsonObject root = JsonParser.parseString(resp.body()).getAsJsonObject();
                    JsonObject data = root.has("data") ? root.getAsJsonObject("data") : null;
                    if (data != null && data.has("exactMatches") && data.get("exactMatches").isJsonArray()) {
                        for (JsonElement elem : data.getAsJsonArray("exactMatches")) {
                            JsonObject match = elem.getAsJsonObject();
                            if (!match.has("file") || !match.get("file").isJsonObject()) {
                                continue;
                            }
                            JsonObject fileObj = match.getAsJsonObject("file");
                            long fp = fileObj.has("fileFingerprint") ? fileObj.get("fileFingerprint").getAsLong() : 0L;
                            ModFileInfo mod = fpToMod.get(fp);
                            if (mod == null) {
                                continue;
                            }
                            ModSide side = interpretCurseForgeGameVersions(fileObj.getAsJsonArray("gameVersions"));
                            result.put(mod.sha256, side);
                            cache.put(mod.sha256, new CacheEntry(side, "curseforge-fingerprint"));
                        }
                    }
                } else {
                    LOGGER.warn("CurseForge fingerprints returned HTTP {}", resp.statusCode());
                }
            } catch (Exception e) {
                LOGGER.warn("CurseForge fingerprint query failed: {}", e.getMessage());
            }
        }

        // 2. Fallback: CurseForge search by name
        for (ModFileInfo mod : mods) {
            if (result.containsKey(mod.sha256) && result.get(mod.sha256) != ModSide.UNKNOWN) {
                continue;
            }
            ModSide side = searchCurseForgeByName(mod.filename, apiKey.trim());
            if (side != ModSide.UNKNOWN) {
                result.put(mod.sha256, side);
                cache.put(mod.sha256, new CacheEntry(side, "curseforge-search"));
            }
        }
    }

    private ModSide searchCurseForgeByName(String filename, String apiKey) {
        String cleanName = cleanModFilename(filename);
        if (cleanName.isBlank()) {
            return ModSide.UNKNOWN;
        }
        try {
            String encoded = URLEncoder.encode(cleanName, StandardCharsets.UTF_8);
            String url = CURSEFORGE_API + "/mods/search?gameId=432&searchFilter=" + encoded + "&pageSize=3";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json")
                    .header("x-api-key", apiKey)
                    .GET()
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return ModSide.UNKNOWN;
            }
            JsonObject root = JsonParser.parseString(resp.body()).getAsJsonObject();
            if (!root.has("data") || !root.get("data").isJsonArray()) {
                return ModSide.UNKNOWN;
            }
            JsonArray data = root.getAsJsonArray("data");
            if (data.isEmpty()) {
                return ModSide.UNKNOWN;
            }
            JsonObject firstMod = data.get(0).getAsJsonObject();
            if (firstMod.has("latestFiles") && firstMod.get("latestFiles").isJsonArray()) {
                JsonArray files = firstMod.getAsJsonArray("latestFiles");
                if (!files.isEmpty()) {
                    JsonObject latest = files.get(0).getAsJsonObject();
                    return interpretCurseForgeGameVersions(latest.getAsJsonArray("gameVersions"));
                }
            }
            return ModSide.UNKNOWN;
        } catch (Exception e) {
            LOGGER.debug("CurseForge search fallback failed for {}: {}", filename, e.getMessage());
            return ModSide.UNKNOWN;
        }
    }

    public static ModSide interpretCurseForgeGameVersions(JsonArray gameVersions) {
        if (gameVersions == null) {
            return ModSide.BOTH_REQUIRED;
        }
        Set<String> tags = new HashSet<>();
        for (JsonElement e : gameVersions) {
            tags.add(e.getAsString().toLowerCase());
        }
        boolean hasClient = tags.contains("client");
        boolean hasServer = tags.contains("server");
        if (hasServer && !hasClient) {
            return ModSide.SERVER_ONLY;
        }
        if (hasClient && !hasServer) {
            return ModSide.CLIENT_ONLY;
        }
        // Both Client & Server tagged, or no side tag specified (CurseForge default for universal mods)
        return ModSide.BOTH_REQUIRED;
    }

    public static String cleanModFilename(String filename) {
        if (filename == null) {
            return "";
        }
        String base = filename;
        if (base.endsWith(".jar") || base.endsWith(".zip")) {
            base = base.substring(0, base.length() - 4);
        }
        base = VERSION_SUFFIX_PATTERN.matcher(base).replaceAll("");
        return base.replace('-', ' ').replace('_', ' ').trim();
    }

    private void loadCache() {
        if (!Files.exists(cachePath)) {
            return;
        }
        try {
            String json = Files.readString(cachePath, StandardCharsets.UTF_8);
            Type mapType = new TypeToken<Map<String, CacheEntry>>() {
            }.getType();
            Map<String, CacheEntry> loaded = GSON.fromJson(json, mapType);
            if (loaded != null) {
                cache.putAll(loaded);
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to load metadata cache: {}", e.getMessage());
        }
    }

    private void saveCache() {
        try {
            Files.createDirectories(cachePath.getParent());
            Files.writeString(cachePath, GSON.toJson(cache), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.warn("Failed to save metadata cache: {}", e.getMessage());
        }
    }
}
