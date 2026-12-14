package com.swsk33.mcserversync.util;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class ModJarUtils {
    private static final Logger LOGGER = LoggerFactory.getLogger("mc-server-sync");
    private static final Pattern TOML_MOD_ID = Pattern.compile("(?m)^\\s*modId\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern VERSION_PART = Pattern.compile(
            "(?i)(?:[-_+](?:fabric|neoforge|forge|quilt|mc\\d+[^-_+]*|v?\\d+\\.\\d+.*)|\\.(?:jar|zip))$"
    );

    private ModJarUtils() {
    }

    /**
     * Reads the primary mod ID from a local mod JAR (fabric.mod.json or mods.toml / neoforge.mods.toml).
     * Returns null if not found or unreadable.
     */
    public static String readModId(Path jarPath) {
        if (jarPath == null) {
            return null;
        }
        String name = jarPath.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".jar")) {
            return null;
        }
        try (ZipFile zip = new ZipFile(jarPath.toFile(), StandardCharsets.UTF_8)) {
            ZipEntry fabricEntry = zip.getEntry("fabric.mod.json");
            if (fabricEntry != null) {
                try (InputStream in = zip.getInputStream(fabricEntry);
                     InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                    JsonObject obj = JsonParser.parseReader(reader).getAsJsonObject();
                    if (obj.has("id") && obj.get("id").isJsonPrimitive()) {
                        String id = obj.get("id").getAsString().trim();
                        if (!id.isEmpty()) {
                            return id.toLowerCase(Locale.ROOT);
                        }
                    }
                }
            }

            for (String tomlPath : new String[]{"META-INF/neoforge.mods.toml", "META-INF/mods.toml"}) {
                ZipEntry tomlEntry = zip.getEntry(tomlPath);
                if (tomlEntry != null) {
                    try (InputStream in = zip.getInputStream(tomlEntry)) {
                        String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                        Matcher m = TOML_MOD_ID.matcher(content);
                        if (m.find()) {
                            String id = m.group(1).trim();
                            if (!id.isEmpty()) {
                                return id.toLowerCase(Locale.ROOT);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Could not read mod id from {}: {}", jarPath.getFileName(), e.getMessage());
        }
        return null;
    }

    /**
     * Fallback: normalizes a mod filename by stripping loader/version suffixes for same-mod comparison
     * when JAR metadata is unavailable.
     */
    public static String normalizeBaseName(String filename) {
        if (filename == null || filename.isBlank()) {
            return "";
        }
        String current = filename.trim();
        for (int i = 0; i < 4; i++) {
            String next = VERSION_PART.matcher(current).replaceAll("");
            if (next.equals(current)) {
                break;
            }
            current = next;
        }
        return current.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }
}
