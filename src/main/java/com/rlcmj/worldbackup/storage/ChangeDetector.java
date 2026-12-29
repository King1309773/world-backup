package com.rlcmj.worldbackup.storage;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagByteArray;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagIntArray;
import net.minecraft.nbt.NBTTagList;
import net.minecraftforge.common.util.Constants;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Computes normalized semantic world fingerprints so automatic backups can be skipped when
 * only transient/clock/idle-timer noise changed (while preserving player, chunk, rule, and mod data).
 */
final class ChangeDetector {
    private static final String SESSION_LOCK = "session.lock";
    private static final String LEVEL_DAT = "level.dat";
    private static final String LEVEL_DAT_OLD = "level.dat_old";
    private static final long MAX_STATS_BYTES = 8L * 1024L * 1024L;
    private static final int MAX_JSON_DEPTH = 32;

    private static final Set<String> VOLATILE_LEVEL_DATA_KEYS = Collections.unmodifiableSet(
        new HashSet<>(Arrays.asList(
            "LastPlayed",
            "Time",
            "DayTime",
            "rainTime",
            "thunderTime",
            "clearWeatherTime"
        )));

    private static final Set<String> VOLATILE_STAT_KEYS = Collections.unmodifiableSet(
        new HashSet<>(Arrays.asList(
            "stat.playOneMinute",
            "stat.timeSinceDeath"
        )));

    private ChangeDetector() { }

    static boolean isIgnoredPath(String relativePath) {
        return SESSION_LOCK.equals(relativePath) || LEVEL_DAT_OLD.equals(relativePath);
    }

    static boolean isStatsJson(String relativePath) {
        if (relativePath == null) {
            return false;
        }
        String lower = relativePath.toLowerCase(Locale.ROOT);
        return lower.startsWith("stats/") && lower.endsWith(".json");
    }

    /**
     * Computes a normalized semantic digest for a single file, or returns {@code fallbackSha256}
     * on any parse/format issue so comparisons fail closed (never falsely skip).
     */
    static String fileSemanticDigest(String relativePath, Path file, String fallbackSha256,
                                     String knownMcaContentHash, BackupCancellation cancellation) {
        if (knownMcaContentHash != null) {
            return knownMcaContentHash;
        }
        if (LEVEL_DAT.equals(relativePath)) {
            try {
                byte[] raw = readBoundedRegularFile(file, NewWorldLevelData.maxNbtBytes());
                return raw == null ? fallbackSha256
                    : fileSemanticDigestFromBytes(relativePath, raw, fallbackSha256);
            } catch (IOException | RuntimeException | OutOfMemoryError failure) {
                return fallbackSha256;
            }
        }
        if (isStatsJson(relativePath)) {
            try {
                byte[] raw = readBoundedRegularFile(file, MAX_STATS_BYTES);
                return raw == null ? fallbackSha256
                    : fileSemanticDigestFromBytes(relativePath, raw, fallbackSha256);
            } catch (IOException | RuntimeException | OutOfMemoryError failure) {
                return fallbackSha256;
            }
        }
        if (AnvilRegionCodec.isCandidatePath(relativePath)) {
            try {
                String chunkContentHash = AnvilRegionCodec.computeChunkContentHash(file, cancellation);
                return chunkContentHash != null ? chunkContentHash : fallbackSha256;
            } catch (IOException | RuntimeException failure) {
                return fallbackSha256;
            }
        }
        return fallbackSha256;
    }

    /**
     * Computes a normalized semantic digest directly from in-memory bytes for {@code level.dat}
     * and {@code stats/*.json}, failing closed to {@code fallbackSha256} on any parse/size issue.
     */
    static String fileSemanticDigestFromBytes(String relativePath, byte[] raw, String fallbackSha256) {
        if (raw == null) {
            return fallbackSha256;
        }
        if (LEVEL_DAT.equals(relativePath)) {
            try {
                if (raw.length > NewWorldLevelData.maxNbtBytes()) {
                    return fallbackSha256;
                }
                NBTTagCompound root;
                try (InputStream in = new ByteArrayInputStream(raw)) {
                    root = NewWorldLevelData.readBoundedGzipNbt(in, NewWorldLevelData.maxNbtBytes());
                }
                if (!root.hasKey("Data", Constants.NBT.TAG_COMPOUND)) {
                    return fallbackSha256;
                }
                NBTTagCompound data = root.getCompoundTag("Data");
                for (String key : VOLATILE_LEVEL_DATA_KEYS) {
                    data.removeTag(key);
                }
                return canonicalNbtSha256(root);
            } catch (IOException | RuntimeException | OutOfMemoryError failure) {
                return fallbackSha256;
            }
        }
        if (isStatsJson(relativePath)) {
            try {
                if (raw.length > MAX_STATS_BYTES) {
                    return fallbackSha256;
                }
                String json = new String(raw, StandardCharsets.UTF_8);
                return canonicalStatsSha256(json, fallbackSha256);
            } catch (IOException | RuntimeException | OutOfMemoryError failure) {
                return fallbackSha256;
            }
        }
        return fallbackSha256;
    }

    private static byte[] readBoundedRegularFile(Path file, long maxBytes) throws IOException {
        BasicFileAttributes attr = Files.readAttributes(file, BasicFileAttributes.class,
            LinkOption.NOFOLLOW_LINKS);
        if (!attr.isRegularFile() || attr.isOther() || attr.isSymbolicLink()
                || RestoredTreeVerifier.isWindowsReparsePoint(file)
                || attr.size() > maxBytes) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(
            (int) Math.min(Math.max(256L, attr.size()), 65536L));
        byte[] buf = new byte[16384];
        long total = 0L;
        try (InputStream in = Files.newInputStream(file, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    return null;
                }
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    /**
     * Combines sorted per-file normalized digests into one world-level semantic SHA-256.
     * Returns {@code null} if any non-ignored file lacks a known semantic digest.
     */
    static String combineManifestHash(SnapshotManifest manifest,
                                      Map<String, String> perFileSemanticDigests) {
        MessageDigest digest = sha256();
        digest.update("wb-semantic-v1\n".getBytes(StandardCharsets.UTF_8));
        TreeMap<String, FileFingerprint> sorted = new TreeMap<>(manifest.getFiles());
        for (Map.Entry<String, FileFingerprint> entry : sorted.entrySet()) {
            String path = entry.getKey();
            if (isIgnoredPath(path)) {
                continue;
            }
            String fileDigest = perFileSemanticDigests != null
                ? perFileSemanticDigests.get(path) : null;
            if (fileDigest == null) {
                if (LEVEL_DAT.equals(path) || isStatsJson(path)
                        || AnvilRegionCodec.isCandidatePath(path)) {
                    return null;
                }
                fileDigest = entry.getValue().getSha256();
            }
            String line = path + "=" + fileDigest + "\n";
            digest.update(line.getBytes(StandardCharsets.UTF_8));
        }
        return ArchiveStore.lowercaseHex(digest.digest());
    }

    static String computeSemanticHash(Path worldRoot, SnapshotManifest manifest,
                                      Map<String, String> knownMcaHashes,
                                      BackupCancellation cancellation) {
        Map<String, String> perFile = new TreeMap<>();
        for (Map.Entry<String, FileFingerprint> entry : manifest.getFiles().entrySet()) {
            String path = entry.getKey();
            if (isIgnoredPath(path)) {
                continue;
            }
            String knownMca = knownMcaHashes != null ? knownMcaHashes.get(path) : null;
            String normalized;
            if (LEVEL_DAT.equals(path) || isStatsJson(path)
                    || (AnvilRegionCodec.isCandidatePath(path) && knownMca == null)) {
                normalized = fileSemanticDigest(path, worldRoot.resolve(path),
                    entry.getValue().getSha256(), knownMca, cancellation);
            } else if (knownMca != null) {
                normalized = knownMca;
            } else {
                normalized = entry.getValue().getSha256();
            }
            perFile.put(path, normalized);
        }
        return combineManifestHash(manifest, perFile);
    }

    private static String canonicalStatsSha256(String json, String fallbackSha256) throws IOException {
        JsonElement parsed = new JsonParser().parse(json);
        if (!parsed.isJsonObject()) {
            return fallbackSha256;
        }
        JsonObject object = parsed.getAsJsonObject();
        TreeMap<String, JsonElement> sortedTop = new TreeMap<>();
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            String key = entry.getKey();
            if (VOLATILE_STAT_KEYS.contains(key)) {
                continue;
            }
            sortedTop.put(key, entry.getValue());
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(4096);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.write("stats-v2\n".getBytes(StandardCharsets.UTF_8));
            out.writeInt(sortedTop.size());
            for (Map.Entry<String, JsonElement> entry : sortedTop.entrySet()) {
                writeLengthPrefixedUtf8(out, entry.getKey());
                if (!writeCanonicalJson(entry.getValue(), out, 1)) {
                    return fallbackSha256;
                }
            }
            out.flush();
        }
        MessageDigest digest = sha256();
        return ArchiveStore.lowercaseHex(digest.digest(buffer.toByteArray()));
    }

    private static boolean writeCanonicalJson(JsonElement element, DataOutputStream out, int depth)
            throws IOException {
        if (depth > MAX_JSON_DEPTH) {
            return false;
        }
        if (element == null || element.isJsonNull()) {
            out.writeByte('0');
            return true;
        }
        if (element.isJsonPrimitive()) {
            JsonPrimitive primitive = element.getAsJsonPrimitive();
            if (primitive.isString()) {
                out.writeByte('s');
                writeLengthPrefixedUtf8(out, primitive.getAsString());
            } else if (primitive.isBoolean()) {
                out.writeByte('b');
                out.writeBoolean(primitive.getAsBoolean());
            } else {
                out.writeByte('n');
                writeLengthPrefixedUtf8(out, primitive.getAsString());
            }
            return true;
        }
        if (element.isJsonArray()) {
            JsonArray arr = element.getAsJsonArray();
            out.writeByte('a');
            out.writeInt(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                if (!writeCanonicalJson(arr.get(i), out, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        if (element.isJsonObject()) {
            JsonObject obj = element.getAsJsonObject();
            TreeMap<String, JsonElement> sorted = new TreeMap<>();
            for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
                sorted.put(entry.getKey(), entry.getValue());
            }
            out.writeByte('o');
            out.writeInt(sorted.size());
            for (Map.Entry<String, JsonElement> entry : sorted.entrySet()) {
                writeLengthPrefixedUtf8(out, entry.getKey());
                if (!writeCanonicalJson(entry.getValue(), out, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static void writeLengthPrefixedUtf8(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String canonicalNbtSha256(NBTTagCompound root) throws IOException {
        MessageDigest digest = sha256();
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(4096);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            writeCanonicalNbt(root, out);
            out.flush();
        }
        return ArchiveStore.lowercaseHex(digest.digest(buffer.toByteArray()));
    }

    private static void writeCanonicalNbt(NBTBase tag, DataOutputStream out) throws IOException {
        byte id = tag.getId();
        out.writeByte(id);
        switch (id) {
            case Constants.NBT.TAG_COMPOUND: {
                NBTTagCompound compound = (NBTTagCompound) tag;
                List<String> keys = new ArrayList<>(compound.getKeySet());
                Collections.sort(keys);
                out.writeInt(keys.size());
                for (String key : keys) {
                    byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
                    out.writeInt(keyBytes.length);
                    out.write(keyBytes);
                    writeCanonicalNbt(compound.getTag(key), out);
                }
                break;
            }
            case Constants.NBT.TAG_LIST: {
                NBTTagList list = (NBTTagList) tag;
                out.writeByte(list.getTagType());
                out.writeInt(list.tagCount());
                for (int i = 0; i < list.tagCount(); i++) {
                    writeCanonicalNbt(list.get(i), out);
                }
                break;
            }
            case Constants.NBT.TAG_BYTE_ARRAY: {
                byte[] data = ((NBTTagByteArray) tag).getByteArray();
                out.writeInt(data.length);
                out.write(data);
                break;
            }
            case Constants.NBT.TAG_INT_ARRAY: {
                int[] data = ((NBTTagIntArray) tag).getIntArray();
                out.writeInt(data.length);
                for (int value : data) {
                    out.writeInt(value);
                }
                break;
            }
            default: {
                // Primitive tags (byte, short, int, long, float, double, string) use stable string repr.
                byte[] encoded = tag.toString().getBytes(StandardCharsets.UTF_8);
                out.writeInt(encoded.length);
                out.write(encoded);
                break;
            }
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }
}
