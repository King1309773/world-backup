package com.rlcmj.worldbackup.storage;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagByteArray;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagIntArray;
import net.minecraft.nbt.NBTTagList;
import net.minecraftforge.common.util.Constants;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestOutputStream;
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
    static final long MAX_STATS_BYTES = 8L * 1024L * 1024L;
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
     * on any parse/format/safety issue so comparisons fail closed (never falsely skip).
     *
     * <p>Note: unlike {@link SnapshotScanner}, intra-world file symlinks are intentionally
     * rejected here so semantic digesting fails closed to the raw file hash.</p>
     */
    static String fileSemanticDigest(String relativePath, Path file, String fallbackSha256,
                                     String knownMcaContentHash, BackupCancellation cancellation) {
        if (knownMcaContentHash != null) {
            return knownMcaContentHash;
        }
        if (LEVEL_DAT.equals(relativePath)) {
            try {
                BasicFileAttributes before = validateRegularFilePreRead(file, NewWorldLevelData.maxNbtBytes());
                if (before == null) {
                    return fallbackSha256;
                }
                String digest;
                long bytesRead;
                try (InputStream raw = Files.newInputStream(file, StandardOpenOption.READ,
                        LinkOption.NOFOLLOW_LINKS);
                     CountingBoundedInputStream bounded = new CountingBoundedInputStream(
                         new BufferedInputStream(raw, 16384), NewWorldLevelData.maxNbtBytes(), cancellation)) {
                    digest = levelDatDigestFromStream(bounded, fallbackSha256);
                    bytesRead = bounded.getBytesRead();
                }
                if (!validateRegularFilePostRead(file, before, bytesRead, false)) {
                    return fallbackSha256;
                }
                return digest;
            } catch (IOException | RuntimeException | OutOfMemoryError failure) {
                return fallbackSha256;
            }
        }
        if (isStatsJson(relativePath)) {
            try {
                BasicFileAttributes before = validateRegularFilePreRead(file, MAX_STATS_BYTES);
                if (before == null) {
                    return fallbackSha256;
                }
                byte[] raw;
                try (InputStream in = Files.newInputStream(file, StandardOpenOption.READ,
                        LinkOption.NOFOLLOW_LINKS)) {
                    raw = readBoundedBytes(in, MAX_STATS_BYTES, cancellation);
                }
                if (raw == null || !validateRegularFilePostRead(file, before, raw.length, true)) {
                    return fallbackSha256;
                }
                return fileSemanticDigestFromBytes(relativePath, raw, fallbackSha256);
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
            if (raw.length > NewWorldLevelData.maxNbtBytes()) {
                return fallbackSha256;
            }
            return levelDatDigestFromStream(new ByteArrayInputStream(raw), fallbackSha256);
        }
        if (isStatsJson(relativePath)) {
            if (raw.length > MAX_STATS_BYTES) {
                return fallbackSha256;
            }
            try {
                String json = decodeStrictUtf8(raw);
                return canonicalStatsSha256(json, fallbackSha256);
            } catch (IOException | RuntimeException | OutOfMemoryError failure) {
                return fallbackSha256;
            }
        }
        return fallbackSha256;
    }

    static String levelDatDigestFromStream(InputStream in, String fallbackSha256) {
        try {
            NBTTagCompound root = NewWorldLevelData.readBoundedGzipNbt(
                in, NewWorldLevelData.maxNbtBytes());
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

    static String statsJsonDigestFromStream(InputStream in, String fallbackSha256,
                                            BackupCancellation cancellation) {
        try {
            byte[] raw = readBoundedBytes(in, MAX_STATS_BYTES, cancellation);
            if (raw == null) {
                return fallbackSha256;
            }
            return fileSemanticDigestFromBytes("stats/stream.json", raw, fallbackSha256);
        } catch (IOException | RuntimeException | OutOfMemoryError failure) {
            return fallbackSha256;
        }
    }

    private static BasicFileAttributes validateRegularFilePreRead(Path file, long maxBytes)
            throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            BasicFileAttributes parentAttr = Files.readAttributes(parent,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!parentAttr.isDirectory() || parentAttr.isOther() || parentAttr.isSymbolicLink()
                    || RestoredTreeVerifier.isWindowsReparsePoint(parent)) {
                return null;
            }
        }
        BasicFileAttributes attr = Files.readAttributes(file, BasicFileAttributes.class,
            LinkOption.NOFOLLOW_LINKS);
        if (!attr.isRegularFile() || attr.isOther() || attr.isSymbolicLink()
                || RestoredTreeVerifier.isWindowsReparsePoint(file)
                || attr.size() > maxBytes) {
            return null;
        }
        return attr;
    }

    private static boolean validateRegularFilePostRead(Path file, BasicFileAttributes before,
                                                       long bytesRead, boolean requireExactReadLength)
            throws IOException {
        BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class,
            LinkOption.NOFOLLOW_LINKS);
        if (!after.isRegularFile() || after.isOther() || after.isSymbolicLink()
                || RestoredTreeVerifier.isWindowsReparsePoint(file)) {
            return false;
        }
        if (after.size() != before.size()
                || !after.lastModifiedTime().equals(before.lastModifiedTime())) {
            return false;
        }
        if (requireExactReadLength && bytesRead != before.size()) {
            return false;
        }
        Object beforeKey = before.fileKey();
        Object afterKey = after.fileKey();
        return beforeKey == null || afterKey == null || beforeKey.equals(afterKey);
    }

    private static byte[] readBoundedBytes(InputStream in, long maxBytes,
                                           BackupCancellation cancellation) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[16384];
        long total = 0L;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (cancellation != null) {
                cancellation.check();
            }
            total += n;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String decodeStrictUtf8(byte[] raw) throws IOException {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        return decoder.decode(ByteBuffer.wrap(raw)).toString();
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
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            reader.setLenient(false);
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                return fallbackSha256;
            }
            reader.beginObject();
            TreeMap<String, byte[]> sortedTop = new TreeMap<>();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if (VOLATILE_STAT_KEYS.contains(key)) {
                    if (!skipJsonBounded(reader, 1)) {
                        return fallbackSha256;
                    }
                    continue;
                }
                ByteArrayOutputStream valBuf = new ByteArrayOutputStream(64);
                try (DataOutputStream valOut = new DataOutputStream(valBuf)) {
                    if (!streamCanonicalJson(reader, valOut, 1)) {
                        return fallbackSha256;
                    }
                    valOut.flush();
                }
                sortedTop.put(key, valBuf.toByteArray());
            }
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                return fallbackSha256;
            }

            MessageDigest digest = sha256();
            try (DataOutputStream out = new DataOutputStream(
                    new DigestOutputStream(NullOutputStream.INSTANCE, digest))) {
                out.write("stats-v2\n".getBytes(StandardCharsets.UTF_8));
                out.writeInt(sortedTop.size());
                for (Map.Entry<String, byte[]> entry : sortedTop.entrySet()) {
                    writeLengthPrefixedUtf8(out, entry.getKey());
                    out.write(entry.getValue());
                }
                out.flush();
            }
            return ArchiveStore.lowercaseHex(digest.digest());
        }
    }

    private static boolean streamCanonicalJson(JsonReader reader, DataOutputStream out, int depth)
            throws IOException {
        if (depth > MAX_JSON_DEPTH) {
            return false;
        }
        JsonToken token = reader.peek();
        switch (token) {
            case NULL:
                reader.nextNull();
                out.writeByte('0');
                return true;
            case BOOLEAN:
                out.writeByte('b');
                out.writeBoolean(reader.nextBoolean());
                return true;
            case STRING:
                out.writeByte('s');
                writeLengthPrefixedUtf8(out, reader.nextString());
                return true;
            case NUMBER:
                out.writeByte('n');
                writeLengthPrefixedUtf8(out, reader.nextString());
                return true;
            case BEGIN_ARRAY: {
                reader.beginArray();
                List<byte[]> items = new ArrayList<>();
                while (reader.hasNext()) {
                    ByteArrayOutputStream itemBuf = new ByteArrayOutputStream(32);
                    try (DataOutputStream itemOut = new DataOutputStream(itemBuf)) {
                        if (!streamCanonicalJson(reader, itemOut, depth + 1)) {
                            return false;
                        }
                        itemOut.flush();
                    }
                    items.add(itemBuf.toByteArray());
                }
                reader.endArray();
                out.writeByte('a');
                out.writeInt(items.size());
                for (byte[] item : items) {
                    out.write(item);
                }
                return true;
            }
            case BEGIN_OBJECT: {
                reader.beginObject();
                TreeMap<String, byte[]> sorted = new TreeMap<>();
                while (reader.hasNext()) {
                    String key = reader.nextName();
                    ByteArrayOutputStream valBuf = new ByteArrayOutputStream(32);
                    try (DataOutputStream valOut = new DataOutputStream(valBuf)) {
                        if (!streamCanonicalJson(reader, valOut, depth + 1)) {
                            return false;
                        }
                        valOut.flush();
                    }
                    sorted.put(key, valBuf.toByteArray());
                }
                reader.endObject();
                out.writeByte('o');
                out.writeInt(sorted.size());
                for (Map.Entry<String, byte[]> entry : sorted.entrySet()) {
                    writeLengthPrefixedUtf8(out, entry.getKey());
                    out.write(entry.getValue());
                }
                return true;
            }
            default:
                return false;
        }
    }

    private static boolean skipJsonBounded(JsonReader reader, int depth) throws IOException {
        if (depth > MAX_JSON_DEPTH) {
            return false;
        }
        JsonToken token = reader.peek();
        switch (token) {
            case NULL:
                reader.nextNull();
                return true;
            case BOOLEAN:
                reader.nextBoolean();
                return true;
            case STRING:
            case NUMBER:
                reader.nextString();
                return true;
            case BEGIN_ARRAY:
                reader.beginArray();
                while (reader.hasNext()) {
                    if (!skipJsonBounded(reader, depth + 1)) {
                        return false;
                    }
                }
                reader.endArray();
                return true;
            case BEGIN_OBJECT:
                reader.beginObject();
                while (reader.hasNext()) {
                    reader.nextName();
                    if (!skipJsonBounded(reader, depth + 1)) {
                        return false;
                    }
                }
                reader.endObject();
                return true;
            default:
                return false;
        }
    }

    private static void writeLengthPrefixedUtf8(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String canonicalNbtSha256(NBTTagCompound root) throws IOException {
        MessageDigest digest = sha256();
        try (DataOutputStream out = new DataOutputStream(
                new DigestOutputStream(NullOutputStream.INSTANCE, digest))) {
            writeCanonicalNbt(root, out);
            out.flush();
        }
        return ArchiveStore.lowercaseHex(digest.digest());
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

    private static final class CountingBoundedInputStream extends FilterInputStream {
        private final long maxBytes;
        private final BackupCancellation cancellation;
        private long bytesRead;

        CountingBoundedInputStream(InputStream in, long maxBytes, BackupCancellation cancellation) {
            super(in);
            this.maxBytes = maxBytes;
            this.cancellation = cancellation;
        }

        long getBytesRead() {
            return bytesRead;
        }

        @Override
        public int read() throws IOException {
            if (cancellation != null) cancellation.check();
            int b = super.read();
            if (b >= 0) {
                bytesRead++;
                if (bytesRead > maxBytes) {
                    throw new IOException("Stream exceeded maximum semantic size");
                }
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (cancellation != null) cancellation.check();
            int n = super.read(b, off, len);
            if (n > 0) {
                bytesRead += n;
                if (bytesRead > maxBytes) {
                    throw new IOException("Stream exceeded maximum semantic size");
                }
            }
            return n;
        }
    }

    private static final class NullOutputStream extends java.io.OutputStream {
        static final NullOutputStream INSTANCE = new NullOutputStream();
        @Override public void write(int b) { }
        @Override public void write(byte[] b, int off, int len) { }
    }
}
