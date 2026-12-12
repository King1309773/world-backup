package com.rlcmj.worldbackup.storage;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.PortablePaths;
import com.rlcmj.worldbackup.core.SnapshotManifest;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Encodes, parses, and validates archive {@code manifest.json} metadata and path relationships. */
final class ArchiveManifestCodec {
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();

    byte[] encode(SnapshotManifest snapshot, List<String> included, List<String> deleted) {
        JsonObject document = new JsonObject();
        document.add("snapshot", gson.toJsonTree(snapshot));
        document.add("includedPaths", strings(included));
        document.add("deletedPaths", strings(deleted));
        return gson.toJson(document).getBytes(StandardCharsets.UTF_8);
    }

    static ArchiveManifest parse(byte[] encoded) throws BackupException {
        try {
            String text = new String(encoded, StandardCharsets.UTF_8);
            JsonElement rootElement = new JsonParser().parse(text);
            if (!rootElement.isJsonObject()) {
                throw ArchiveStore.corruptArchive(null);
            }
            JsonObject root = rootElement.getAsJsonObject();
            JsonObject snapshot = requiredObject(root, "snapshot");
            JsonObject files = requiredObject(snapshot, "files");
            Map<String, FileFingerprint> parsedFiles = new TreeMap<>();
            Set<String> portablePaths = new HashSet<>();
            for (Map.Entry<String, JsonElement> entry : files.entrySet()) {
                String path = PortablePaths.normalizeRelativePath(entry.getKey());
                if (!portablePaths.add(path.toLowerCase(Locale.ROOT))
                        || !entry.getValue().isJsonObject()) {
                    throw ArchiveStore.corruptArchive(null);
                }
                JsonObject value = entry.getValue().getAsJsonObject();
                long size = requiredLong(value, "size");
                long modified = requiredLong(value, "modifiedTimeMillis");
                String sha = requiredString(value, "sha256");
                FileFingerprint fingerprint = new FileFingerprint(size, modified, sha);
                requireValidFingerprint(fingerprint, path);
                parsedFiles.put(path, fingerprint);
            }
            SnapshotManifest parsedSnapshot = new SnapshotManifest(parsedFiles);
            List<String> included = requiredPaths(root, "includedPaths");
            List<String> deleted = requiredPaths(root, "deletedPaths");
            validateRelationships(parsedSnapshot, included, deleted);
            return new ArchiveManifest(parsedSnapshot, included, deleted);
        } catch (BackupException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw ArchiveStore.corruptArchive(failure);
        }
    }

    static SnapshotManifest validatedManifest(SnapshotManifest manifest) {
        Map<String, FileFingerprint> sorted = new TreeMap<>();
        Set<String> normalized = new HashSet<>();
        for (Map.Entry<String, FileFingerprint> entry : manifest.getFiles().entrySet()) {
            String path = PortablePaths.normalizeRelativePath(entry.getKey());
            if (!normalized.add(path.toLowerCase(Locale.ROOT))
                    || entry.getValue() == null) {
                throw new IllegalArgumentException("Duplicate or null manifest path: " + path);
            }
            requireValidFingerprint(entry.getValue(), path);
            sorted.put(path, entry.getValue());
        }
        return new SnapshotManifest(sorted);
    }

    static List<String> validatedPaths(List<String> paths, String name) {
        Objects.requireNonNull(paths, name);
        Set<String> normalized = new TreeSet<>();
        Set<String> portableKeys = new HashSet<>();
        for (String path : paths) {
            String portable = PortablePaths.normalizeRelativePath(path);
            if (!normalized.add(portable)
                    || !portableKeys.add(portable.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Duplicate " + name + " path: " + portable);
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(normalized));
    }

    static void validateRelationships(SnapshotManifest manifest,
                                      List<String> included,
                                      List<String> deleted) {
        Set<String> manifestKeys = new HashSet<>();
        for (String path : manifest.getFiles().keySet()) {
            manifestKeys.add(path.toLowerCase(Locale.ROOT));
        }
        Set<String> includedKeys = new HashSet<>();
        for (String path : included) {
            if (!manifest.getFiles().containsKey(path)) {
                throw new IllegalArgumentException("Included path is absent from snapshot: "
                    + path);
            }
            includedKeys.add(path.toLowerCase(Locale.ROOT));
        }
        for (String path : deleted) {
            String portableKey = path.toLowerCase(Locale.ROOT);
            if (includedKeys.contains(portableKey) || manifestKeys.contains(portableKey)) {
                throw new IllegalArgumentException("Deleted path is present in snapshot: "
                    + path);
            }
        }
    }

    private static JsonArray strings(List<String> paths) {
        JsonArray values = new JsonArray();
        for (String path : paths) {
            values.add(new JsonPrimitive(path));
        }
        return values;
    }

    private static JsonObject requiredObject(JsonObject parent, String name)
            throws BackupException {
        JsonElement value = parent.get(name);
        if (value == null || !value.isJsonObject()) {
            throw ArchiveStore.corruptArchive(null);
        }
        return value.getAsJsonObject();
    }

    private static long requiredLong(JsonObject parent, String name) throws BackupException {
        String value = requiredString(parent, name);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException failure) {
            throw ArchiveStore.corruptArchive(failure);
        }
    }

    private static String requiredString(JsonObject parent, String name) throws BackupException {
        JsonElement value = parent.get(name);
        if (value == null || !value.isJsonPrimitive()
                || !value.getAsJsonPrimitive().isString() && name.equals("sha256")) {
            throw ArchiveStore.corruptArchive(null);
        }
        return value.getAsString();
    }

    private static List<String> requiredPaths(JsonObject parent, String name)
            throws BackupException {
        JsonElement value = parent.get(name);
        if (value == null || !value.isJsonArray()) {
            throw ArchiveStore.corruptArchive(null);
        }
        List<String> raw = new ArrayList<>();
        for (JsonElement item : value.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                throw ArchiveStore.corruptArchive(null);
            }
            raw.add(item.getAsString());
        }
        try {
            return validatedPaths(raw, name);
        } catch (IllegalArgumentException | NullPointerException failure) {
            throw ArchiveStore.corruptArchive(failure);
        }
    }

    private static void requireValidFingerprint(FileFingerprint fingerprint, String path) {
        String sha256 = fingerprint.getSha256();
        if (sha256 == null || sha256.length() != 64) {
            throw new IllegalArgumentException("Invalid SHA-256 for path: " + path);
        }
        for (int index = 0; index < sha256.length(); index++) {
            char value = sha256.charAt(index);
            if (value < '0' || value > '9' && value < 'a' || value > 'f') {
                throw new IllegalArgumentException("Invalid SHA-256 for path: " + path);
            }
        }
    }

    static final class ArchiveManifest {
        final SnapshotManifest snapshot;
        final List<String> included;
        final List<String> deleted;

        ArchiveManifest(SnapshotManifest snapshot, List<String> included, List<String> deleted) {
            this.snapshot = snapshot;
            this.included = included;
            this.deleted = deleted;
        }
    }
}
