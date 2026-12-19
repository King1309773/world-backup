package com.rlcmj.worldbackup.storage;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.MalformedJsonException;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupStorageFormat;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.Reader;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Strict token traversal which retains only schema fields and typed model values. */
final class StrictCatalogReader {
    private enum Kind {
        CATALOG, VERSION, MANIFEST, FILES, FINGERPRINT, VERSIONS, PATHS,
        STRING, OPTIONAL_STRING, LONG, BOOLEAN, FORMAT, LABEL, PINNED,
        STORAGE_FORMAT, OPTIONAL_SHA256, UNKNOWN
    }

    private static final String[] CATALOG_FIELDS = {"formatVersion", "worldId", "displayName", "versions"};
    private static final Kind[] CATALOG_KINDS = {Kind.FORMAT, Kind.STRING, Kind.STRING, Kind.VERSIONS};
    private static final String[] VERSION_FIELDS = {"id", "createdAt", "trigger", "mode", "archiveName",
        "parentId", "baseId", "visible", "originalBytes", "archiveBytes", "durationMillis", "manifest",
        "changedPaths", "deletedPaths", "label", "pinned", "storageFormat", "recipeSha256", "semanticHash"};
    private static final Kind[] VERSION_KINDS = {Kind.STRING, Kind.LONG, Kind.STRING, Kind.STRING,
        Kind.STRING, Kind.OPTIONAL_STRING, Kind.OPTIONAL_STRING, Kind.BOOLEAN, Kind.LONG, Kind.LONG,
        Kind.LONG, Kind.MANIFEST, Kind.PATHS, Kind.PATHS, Kind.LABEL, Kind.PINNED,
        Kind.STORAGE_FORMAT, Kind.OPTIONAL_SHA256, Kind.OPTIONAL_SHA256};
    private static final String[] MANIFEST_FIELDS = {"files"};
    private static final Kind[] MANIFEST_KINDS = {Kind.FILES};
    private static final String[] FINGERPRINT_FIELDS = {"size", "modifiedTimeMillis", "sha256"};
    private static final Kind[] FINGERPRINT_KINDS = {Kind.LONG, Kind.LONG, Kind.STRING};

    private final StrictJsonInput input;
    private final JsonReader reader;
    private final CatalogStore.ParseObserver observer;
    // Keep semantic failure until the entire strict document and its version are known.
    private boolean invalid;
    // These keys were unknown in format 1. Only valid non-default metadata is ambiguous there.
    private boolean invalidMetadata;
    private boolean effectiveMetadata;
    // CAS fields were introduced in format 3 and must not appear in format 1 or 2.
    private boolean hasCasFields;
    private boolean invalidCasMetadata;

    private StrictCatalogReader(Reader source, int limit, BackupCancellation cancellation,
                                CatalogStore.ParseObserver observer) {
        input = new StrictJsonInput(source, limit, cancellation);
        reader = new JsonReader(input);
        reader.setLenient(false);
        this.observer = observer;
    }

    /** Production Reader seam. The caller owns and closes the decoded source. */
    static BackupCatalog read(Reader source, int limit, BackupCancellation cancellation,
                              CatalogStore.ParseObserver observer) throws BackupException {
        StrictCatalogReader parser = new StrictCatalogReader(source, limit, cancellation, observer);
        try {
            Object root;
            try {
                root = parser.value(Kind.CATALOG, 1);
                parser.input.checkCancellation();
                if (parser.reader.peek() != JsonToken.END_DOCUMENT) {
                    throw new StrictJsonInput.SyntaxException("Trailing JSON content");
                }
            } catch (MalformedJsonException | EOFException failure) {
                // EOFException from the source is I/O; one created by Gson is syntax.
                if (parser.input.sourceFailure() != null) throw parser.input.sourceFailure();
                parser.input.drain();
                throw new BackupException("worldbackup.error.catalog_corrupt", failure);
            } catch (RuntimeException | StackOverflowError failure) {
                parser.input.drain();
                throw new BackupException("worldbackup.error.catalog_corrupt", failure);
            }
            parser.input.checkCancellation();
            return parser.catalog((Object[]) root);
        } catch (BackupException failure) {
            throw failure;
        } catch (InterruptedIOException failure) {
            throw new BackupException("worldbackup.error.cancelled", failure);
        } catch (StrictJsonInput.TooLargeException failure) {
            throw new BackupException("worldbackup.error.catalog_too_large", failure);
        } catch (IOException failure) {
            throw new BackupException("worldbackup.error.catalog_read", failure);
        } catch (RuntimeException | StackOverflowError failure) {
            throw new BackupException("worldbackup.error.catalog_corrupt", failure);
        } catch (OutOfMemoryError failure) {
            throw new BackupException("worldbackup.error.catalog_too_large", failure);
        }
    }

    private Object value(Kind kind, int depth) throws IOException {
        input.checkCancellation();
        if (observer != null) observer.beforeValue();
        input.checkCancellation();
        if (depth > CatalogStore.MAX_JSON_DEPTH) {
            throw new StrictJsonInput.SyntaxException("JSON nesting exceeds " + CatalogStore.MAX_JSON_DEPTH);
        }
        JsonToken token = reader.peek();
        if (kind == Kind.STORAGE_FORMAT || kind == Kind.OPTIONAL_SHA256) {
            hasCasFields = true;
        }
        Object result;
        if (kind == Kind.UNKNOWN) {
            unknown(token, depth);
            result = null;
        } else if ((kind == Kind.OPTIONAL_STRING || kind == Kind.OPTIONAL_SHA256)
                && token == JsonToken.NULL) {
            reader.nextNull();
            result = null;
        } else if (token != tokenFor(kind)) {
            if (kind == Kind.LABEL || kind == Kind.PINNED) invalidMetadata = true;
            else if (kind == Kind.STORAGE_FORMAT || kind == Kind.OPTIONAL_SHA256) invalidCasMetadata = true;
            else invalid = true;
            unknown(token, depth);
            result = null;
        } else {
            switch (kind) {
                case CATALOG: result = fields(CATALOG_FIELDS, CATALOG_KINDS, depth); break;
                case VERSION: result = version(fields(VERSION_FIELDS, VERSION_KINDS, depth)); break;
                case MANIFEST: result = manifest(fields(MANIFEST_FIELDS, MANIFEST_KINDS, depth)); break;
                case FINGERPRINT:
                    result = fingerprint(fields(FINGERPRINT_FIELDS, FINGERPRINT_KINDS, depth)); break;
                case FILES: result = files(depth); break;
                case VERSIONS: result = array(Kind.VERSION, depth); break;
                case PATHS: result = array(Kind.STRING, depth); break;
                case STRING: case OPTIONAL_STRING: result = reader.nextString(); break;
                case LONG: result = longValue(reader.nextString()); break;
                case FORMAT: result = formatValue(reader.nextString()); break;
                case BOOLEAN: result = reader.nextBoolean(); break;
                case LABEL: result = label(reader.nextString()); break;
                case PINNED:
                    boolean pinned = reader.nextBoolean();
                    effectiveMetadata |= pinned;
                    result = pinned;
                    break;
                case STORAGE_FORMAT: result = storageFormat(reader.nextString()); break;
                case OPTIONAL_SHA256: result = optionalSha256(reader.nextString()); break;
                default: throw new AssertionError(kind);
            }
        }
        input.checkCancellation();
        return result;
    }

    private static JsonToken tokenFor(Kind kind) {
        switch (kind) {
            case CATALOG: case VERSION: case MANIFEST: case FILES: case FINGERPRINT:
                return JsonToken.BEGIN_OBJECT;
            case VERSIONS: case PATHS: return JsonToken.BEGIN_ARRAY;
            case STRING: case OPTIONAL_STRING: case LABEL: case STORAGE_FORMAT: case OPTIONAL_SHA256:
                return JsonToken.STRING;
            case LONG: case FORMAT: return JsonToken.NUMBER;
            case BOOLEAN: case PINNED: return JsonToken.BOOLEAN;
            default: throw new AssertionError(kind);
        }
    }

    private Object[] fields(String[] fields, Kind[] kinds, int depth) throws IOException {
        Object[] values = new Object[fields.length];
        Set<String> names = new HashSet<>();
        reader.beginObject();
        while (reader.hasNext()) {
            String name = name(names);
            int field = -1;
            for (int index = 0; index < fields.length; index++) {
                if (fields[index].equals(name)) { field = index; break; }
            }
            Object parsed = value(field < 0 ? Kind.UNKNOWN : kinds[field], depth + 1);
            if (field >= 0) values[field] = parsed;
        }
        reader.endObject();
        invalid |= hasMissing(values, kinds);
        return values;
    }

    private String name(Set<String> names) throws IOException {
        input.checkCancellation();
        String name = reader.nextName();
        input.checkCancellation();
        if (!names.add(name)) throw new StrictJsonInput.SyntaxException("Duplicate JSON field: " + name);
        return name;
    }

    private List<Object> array(Kind element, int depth) throws IOException {
        List<Object> values = new ArrayList<>();
        reader.beginArray();
        while (reader.hasNext()) {
            Object parsed = value(element, depth + 1);
            if (element == Kind.STRING && parsed != null) rawPath((String) parsed);
            values.add(parsed);
        }
        reader.endArray();
        return values;
    }

    private Map<String, FileFingerprint> files(int depth) throws IOException {
        Map<String, FileFingerprint> files = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        reader.beginObject();
        while (reader.hasNext()) {
            String name = name(names);
            rawPath(name);
            files.put(name, (FileFingerprint) value(Kind.FINGERPRINT, depth + 1));
        }
        reader.endObject();
        return files;
    }

    private void unknown(JsonToken token, int depth) throws IOException {
        switch (token) {
            case BEGIN_OBJECT:
                Set<String> names = new HashSet<>();
                reader.beginObject();
                while (reader.hasNext()) {
                    name(names);
                    value(Kind.UNKNOWN, depth + 1);
                }
                reader.endObject();
                break;
            case BEGIN_ARRAY:
                reader.beginArray();
                while (reader.hasNext()) value(Kind.UNKNOWN, depth + 1);
                reader.endArray();
                break;
            case STRING: case NUMBER: case BOOLEAN: case NULL:
                // Scalar skipping avoids retaining large unknown strings. Containers
                // always traverse above for depth, duplicate-key and observer checks.
                reader.skipValue();
                break;
            default: throw new StrictJsonInput.SyntaxException("Unexpected JSON token: " + token);
        }
    }

    private Long longValue(String encoded) {
        if (integer(encoded)) {
            try { return Long.valueOf(encoded); }
            catch (NumberFormatException failure) { /* Retain semantic failure. */ }
        }
        invalid = true;
        return null;
    }

    private static final int MAX_FORMAT_VERSION_DIGITS = 64;

    private Object formatValue(String encoded) {
        if (!integer(encoded)) {
            invalid = true;
            return null;
        }
        if (encoded.length() > MAX_FORMAT_VERSION_DIGITS) {
            return encoded.substring(0, MAX_FORMAT_VERSION_DIGITS) + "...";
        }
        return new BigInteger(encoded);
    }

    private static boolean integer(String encoded) {
        if (encoded == null || encoded.isEmpty()) return false;
        int index = 0;
        if (encoded.charAt(0) == '-') {
            if (encoded.length() == 1) return false;
            index = 1;
        }
        char first = encoded.charAt(index);
        if (first == '0') return index + 1 == encoded.length();
        if (first < '1' || first > '9') return false;
        for (int cursor = index + 1; cursor < encoded.length(); cursor++) {
            char digit = encoded.charAt(cursor);
            if (digit < '0' || digit > '9') return false;
        }
        return true;
    }

    private BackupStorageFormat storageFormat(String value) {
        try {
            return BackupStorageFormat.valueOf(value);
        } catch (IllegalArgumentException failure) {
            invalidCasMetadata = true;
            return null;
        }
    }

    private String optionalSha256(String value) {
        if (!BackupVersion.isValidSha256(value)) {
            invalidCasMetadata = true;
            return null;
        }
        return value;
    }

    private String label(String label) {
        if (!BackupVersion.isValidLabel(label)) {
            invalidMetadata = true;
            return null;
        }
        effectiveMetadata |= !label.isEmpty();
        return label;
    }

    private void rawPath(String path) {
        try {
            if (!path.equals(SnapshotManifest.normalizePath(path))) invalid = true;
        } catch (RuntimeException failure) { invalid = true; }
    }

    private FileFingerprint fingerprint(Object[] fields) {
        if (invalid || hasMissing(fields, FINGERPRINT_KINDS)) return null;
        try { return new FileFingerprint((Long) fields[0], (Long) fields[1], (String) fields[2]); }
        catch (RuntimeException failure) { invalid = true; return null; }
    }

    @SuppressWarnings("unchecked")
    private SnapshotManifest manifest(Object[] fields) {
        if (invalid || hasMissing(fields, MANIFEST_KINDS)) return null;
        try { return new SnapshotManifest((Map<String, FileFingerprint>) fields[0]); }
        catch (RuntimeException failure) { invalid = true; return null; }
    }

    @SuppressWarnings("unchecked")
    private BackupVersion version(Object[] fields) {
        if (invalid || hasMissing(fields, VERSION_KINDS)) return null;
        try {
            BackupVersion version = new BackupVersion((String) fields[0], (Long) fields[1],
                BackupTrigger.valueOf((String) fields[2]), BackupMode.valueOf((String) fields[3]),
                (String) fields[4], (String) fields[5], (String) fields[6], (Boolean) fields[7],
                (Long) fields[8], (Long) fields[9], (Long) fields[10], (SnapshotManifest) fields[11],
                (List<String>) fields[12], (List<String>) fields[13]);
            String label = fields[14] == null ? "" : (String) fields[14];
            boolean pinned = Boolean.TRUE.equals(fields[15]);
            if (pinned && !version.canEditMetadata()) {
                invalidMetadata = true;
                return version;
            }
            BackupVersion result = label.isEmpty() && !pinned ? version : version.withMetadata(label, pinned);
            BackupStorageFormat storageFormat = (BackupStorageFormat) fields[16];
            String recipeSha256 = (String) fields[17];
            String semanticHash = (String) fields[18];
            if (storageFormat != null || recipeSha256 != null || semanticHash != null) {
                BackupStorageFormat effectiveFormat = storageFormat == null
                    ? BackupStorageFormat.ZIP : storageFormat;
                if (effectiveFormat == BackupStorageFormat.CAS_PACK_V1) {
                    if (recipeSha256 == null || result.getParentId() != null || result.getBaseId() != null
                            || (result.getMode() != BackupMode.INCREMENTAL && result.getMode() != BackupMode.FULL)) {
                        invalidCasMetadata = true;
                        return result;
                    }
                } else if (recipeSha256 != null) {
                    invalidCasMetadata = true;
                    return result;
                }
                result = result.withCasMetadata(effectiveFormat, recipeSha256, semanticHash);
            }
            return result;
        } catch (RuntimeException failure) { invalid = true; return null; }
    }

    private static boolean hasMissing(Object[] fields, Kind[] kinds) {
        for (int index = 0; index < fields.length; index++) {
            Kind kind = kinds[index];
            if (fields[index] == null && kind != Kind.OPTIONAL_STRING
                    && kind != Kind.LABEL && kind != Kind.PINNED
                    && kind != Kind.STORAGE_FORMAT && kind != Kind.OPTIONAL_SHA256) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private BackupCatalog catalog(Object[] fields) throws BackupException, InterruptedIOException {
        if (fields == null || fields[0] == null) throw corrupt();
        if (fields[0] instanceof String) {
            throw new BackupException("worldbackup.error.catalog_version", fields[0]);
        }
        BigInteger format = (BigInteger) fields[0];
        boolean legacy = BigInteger.valueOf(BackupCatalog.FORMAT_VERSION).equals(format);
        boolean metadata = BigInteger.valueOf(BackupCatalog.METADATA_FORMAT_VERSION).equals(format);
        boolean cas = BigInteger.valueOf(BackupCatalog.CAS_FORMAT_VERSION).equals(format);
        if (!legacy && !metadata && !cas) {
            Object argument = format.bitLength() < Integer.SIZE - 1 ? format.intValue() : format.toString();
            throw new BackupException("worldbackup.error.catalog_version", argument);
        }
        if (invalid || (legacy ? (effectiveMetadata || hasCasFields)
                : metadata ? (invalidMetadata || hasCasFields)
                : (invalidMetadata || invalidCasMetadata))) {
            throw corrupt();
        }
        BackupCatalog catalog = BackupCatalog.empty((String) fields[1], (String) fields[2],
            format.intValue());
        for (BackupVersion version : (List<BackupVersion>) fields[3]) catalog.add(version);
        CatalogStore.validate(catalog);
        input.checkCancellation();
        return catalog;
    }

    private static BackupException corrupt() { return new BackupException("worldbackup.error.catalog_corrupt"); }
}
