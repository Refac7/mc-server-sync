package com.swsk33.mcserversync.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class SyncConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("mc-server-sync");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("mc-server-sync.json");

    private static SyncConfig instance;

    public enum UnknownSidePolicy {
        SYNC,
        SKIP
    }

    public enum ApiPriority {
        MODRINTH_FIRST,
        CURSEFORGE_FIRST
    }

    public enum SyncSourceMode {
        MODS_ONLY,
        CLIENT_MODS_ONLY,
        BOTH_FOLDERS
    }

    public String serverHost = "127.0.0.1";
    public int serverPort = 25566;
    public String modFolder = "";

    /**
     * Default: true — only sync mods required on both server and client (detected via Modrinth/CurseForge API).
     */
    public boolean onlySyncBothSideMods = true;

    /**
     * Legacy boolean kept for backwards-compatible migration from older config files.
     */
    public boolean fetchClientMods = false;

    /**
     * Default: CLIENT_MODS_ONLY — sync source folders on the server (mods only, client-mods only, or both).
     */
    public SyncSourceMode syncSourceMode = SyncSourceMode.CLIENT_MODS_ONLY;

    /**
     * Default: true — when fetchClientMods is enabled, also filter client-mods to only sync both-side mods.
     */
    public boolean onlySyncBothSideClientMods = true;

    /**
     * Default: true — automatically remove/backup old versions of mods that are synced from the server.
     */
    public boolean replaceOldModVersions = true;

    /**
     * Default: false — do NOT delete extra mods present only on the client.
     */
    public boolean removeExtraClientMods = false;

    /**
     * Default: true — if removeExtraClientMods is enabled, move removed mods to mod-backup instead of permanent deletion.
     */
    public boolean softRemove = true;

    /**
     * Default: true — automatically run sync in background when Minecraft client starts.
     */
    public boolean autoSyncOnStartup = true;

    public UnknownSidePolicy unknownSidePolicy = UnknownSidePolicy.SYNC;
    public ApiPriority apiPriority = ApiPriority.MODRINTH_FIRST;
    public String curseForgeApiKey = "";
    public int fetchConcurrency = 3;
    public List<String> ignoreFileNames = new ArrayList<>(List.of("example-mod.jar"));

    public static synchronized SyncConfig getInstance() {
        if (instance == null) {
            instance = load();
        }
        return instance;
    }

    public static synchronized SyncConfig load() {
        if (Files.exists(CONFIG_PATH)) {
            try {
                String json = Files.readString(CONFIG_PATH, StandardCharsets.UTF_8);
                SyncConfig loaded = GSON.fromJson(json, SyncConfig.class);
                if (loaded != null) {
                    loaded.sanitize();
                    return loaded;
                }
            } catch (Exception e) {
                LOGGER.error("Failed to read config {}, using defaults: {}", CONFIG_PATH, e.getMessage());
            }
        }
        SyncConfig defaults = new SyncConfig();
        defaults.save();
        return defaults;
    }

    public synchronized void save() {
        sanitize();
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            Files.writeString(CONFIG_PATH, GSON.toJson(this), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.error("Failed to save config {}: {}", CONFIG_PATH, e.getMessage());
        }
    }

    public synchronized void resetDefaults() {
        SyncConfig defaults = new SyncConfig();
        this.serverHost = defaults.serverHost;
        this.serverPort = defaults.serverPort;
        this.modFolder = defaults.modFolder;
        this.onlySyncBothSideMods = defaults.onlySyncBothSideMods;
        this.fetchClientMods = defaults.fetchClientMods;
        this.syncSourceMode = SyncSourceMode.CLIENT_MODS_ONLY;
        this.onlySyncBothSideClientMods = defaults.onlySyncBothSideClientMods;
        this.replaceOldModVersions = defaults.replaceOldModVersions;
        this.removeExtraClientMods = defaults.removeExtraClientMods;
        this.softRemove = defaults.softRemove;
        this.autoSyncOnStartup = defaults.autoSyncOnStartup;
        this.unknownSidePolicy = defaults.unknownSidePolicy;
        this.apiPriority = defaults.apiPriority;
        this.curseForgeApiKey = defaults.curseForgeApiKey;
        this.fetchConcurrency = defaults.fetchConcurrency;
        this.ignoreFileNames = new ArrayList<>(defaults.ignoreFileNames);
    }

    public void sanitize() {
        if (serverHost == null || serverHost.isBlank()) {
            serverHost = "127.0.0.1";
        }
        if (serverPort < 1 || serverPort > 65535) {
            serverPort = 25566;
        }
        if (modFolder == null) {
            modFolder = "";
        }
        if (syncSourceMode == null) {
            syncSourceMode = fetchClientMods ? SyncSourceMode.BOTH_FOLDERS : SyncSourceMode.CLIENT_MODS_ONLY;
        }
        fetchClientMods = (syncSourceMode != SyncSourceMode.MODS_ONLY);
        if (unknownSidePolicy == null) {
            unknownSidePolicy = UnknownSidePolicy.SYNC;
        }
        if (apiPriority == null) {
            apiPriority = ApiPriority.MODRINTH_FIRST;
        }
        if (curseForgeApiKey == null) {
            curseForgeApiKey = "";
        }
        if (fetchConcurrency < 1) {
            fetchConcurrency = 1;
        } else if (fetchConcurrency > 16) {
            fetchConcurrency = 16;
        }
        if (ignoreFileNames == null) {
            ignoreFileNames = new ArrayList<>();
        }
    }

    public Path resolveModFolder() {
        if (modFolder == null || modFolder.isBlank()) {
            return FabricLoader.getInstance().getGameDir().resolve("mods");
        }
        Path p = Path.of(modFolder.trim());
        if (!p.isAbsolute()) {
            p = FabricLoader.getInstance().getGameDir().resolve(p);
        }
        return p.normalize();
    }

    public Path resolveBackupFolder() {
        return FabricLoader.getInstance().getGameDir().resolve("mod-backup");
    }

    public String getBaseUrl() {
        return "http://" + serverHost.trim() + ":" + serverPort;
    }
}
