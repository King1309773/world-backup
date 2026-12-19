package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class StrictCatalogReaderTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    // Mechanical baseline from 0790097: CatalogStore -> LegacyCatalogStore only
    // (class and constructors). Keep it test-only so the comparison stays independent.
    private static final String EMPTY = "{\"formatVersion\":1,\"worldId\":\"World1\","
        + "\"displayName\":\"World\",\"versions\":[]}";
    private static final String FULL = "{\"formatVersion\":1,\"worldId\":\"World1\",\"displayName\":\"World\","
        + "\"versions\":[{\"id\":\"v1\",\"createdAt\":1,\"trigger\":\"MANUAL\",\"mode\":\"FULL\","
        + "\"archiveName\":\"v1.zip\",\"parentId\":null,\"baseId\":null,\"visible\":true,"
        + "\"originalBytes\":2,\"archiveBytes\":3,\"durationMillis\":4,"
        + "\"manifest\":{\"files\":{\"level.dat\":{\"size\":12,\"modifiedTimeMillis\":34,\"sha256\":\"abc\"}}},"
        + "\"changedPaths\":[\"level.dat\"],\"deletedPaths\":[\"old.dat\"]}]}";

    @Test public void cancelsDuringTokensBeforeReadingLargeSuffix() throws Exception {
        BackupCancellation cancellation = new BackupCancellation();
        CountingReader source = new CountingReader(EMPTY.substring(0, EMPTY.length() - 1)
            + ",\"unknown\":[0,0,0,0,0,0,0,0,0,0,", 10_000_000L, 7);
        AtomicInteger tokens = new AtomicInteger();
        BackupException error = assertThrows(BackupException.class, () -> read(source,
            CatalogStore.MAX_INDEX_CHARS, cancellation, () -> {
                if (tokens.incrementAndGet() == 12) cancellation.cancel();
            }));
        assertEquals("worldbackup.error.cancelled", error.getTranslationKey());
        assertEquals(12, tokens.get());
        assertTrue("read the large suffix before cancellation: " + source.consumed,
            source.consumed < 512);
        assertTrue(source.largestRequest <= 4096);
    }

    @Test public void lexicalStateSurvivesEveryChunkBoundary() throws Exception {
        String escaped = EMPTY.replace("World\"", "W\\u006f\\u0072ld\\t\\n\\r\\b\\f\\/\\\\\\\"中😀\"");
        for (int chunk : new int[] {1, 2, 7, 4096}) {
            assertMatchesLegacy(escaped, chunk);
            assertMatchesLegacy(EMPTY.replace("World\"", "\\uD83D\\uDE00\""), chunk);
            for (String bad : Arrays.asList("\\u123x", "\\x", "\\u", "\\u123", "\\")) {
                assertMatchesLegacy(EMPTY.replace("World\"", bad + "\""), chunk);
            }
            assertMatchesLegacy(EMPTY.replace("World\"", "raw\u0001\""), chunk);
            assertMatchesLegacy(EMPTY + "\u0000", chunk);
        }
    }

    @Test public void matchesLegacyGoldenAndUnknownFieldsAcrossChunks() throws Exception {
        List<String> valid = Arrays.asList(EMPTY, FULL,
            "{\"versions\":[],\"displayName\":\"World\",\"worldId\":\"World1\",\"formatVersion\":1}",
            FULL.replace("\"parentId\":null,\"baseId\":null,", ""),
            FULL.replace("\"size\":12,\"modifiedTimeMillis\":34,\"sha256\":\"abc\"",
                "\"sha256\":\"abc\",\"modifiedTimeMillis\":34,\"size\":12")
                .replace("\"id\":\"v1\",\"createdAt\":1,", "")
                .replace("\"mode\":\"FULL\",", "\"mode\":\"FULL\",\"createdAt\":1,\"id\":\"v1\","),
            FULL.replace("\"modifiedTimeMillis\":34", "\"modifiedTimeMillis\":-9223372036854775808")
                .replace("\"size\":12", "\"size\":9223372036854775807"),
            withUnknown("{\"nested\":[{},[],null,true,false,1e999999999999999999999,"
                + "-2.5e-99,92233720368547758080,\"text\"]}"),
            FULL.replace("\"id\":\"v1\"", "\"other\":{\"x\":[1]},\"id\":\"v1\"")
                .replace("\"size\":12", "\"other\":[1e2],\"size\":12")
                .replace("\"files\":{", "\"extra\":{\"x\":1},\"files\":{")
        );
        for (String json : valid) {
            for (int chunk : new int[] {1, 2, 7, 4096}) assertMatchesLegacy(json, chunk);
        }
    }

    @Test public void matchesLegacyRequiredTypesSemanticsAndPaths() throws Exception {
        List<String> invalid = new ArrayList<>();
        for (String field : Arrays.asList("worldId", "displayName", "versions")) {
            String original = field.equals("versions") ? "[]" : field.equals("worldId") ? "\"World1\"" : "\"World\"";
            for (String value : Arrays.asList("null", "0", "true", "{}")) {
                invalid.add(EMPTY.replace("\"" + field + "\":" + original, "\"" + field + "\":" + value));
            }
            invalid.add(EMPTY.replace("\"" + field + "\":" + original, "\"unknown\":" + original));
        }
        for (String pair : Arrays.asList("id=\"v1\"", "createdAt=1", "trigger=\"MANUAL\"", "mode=\"FULL\"",
                "archiveName=\"v1.zip\"", "visible=true", "originalBytes=2", "archiveBytes=3",
                "durationMillis=4", "size=12", "modifiedTimeMillis=34", "sha256=\"abc\"")) {
            String[] parts = pair.split("=", 2);
            String old = "\"" + parts[0] + "\":" + parts[1];
            invalid.add(FULL.replace(old, "\"unused\":" + parts[1]));
            for (String value : Arrays.asList("null", "{}", "[]", "false", "\"12\"", "12.0", "1e0", "9223372036854775808")) {
                invalid.add(FULL.replace(old, "\"" + parts[0] + "\":" + value));
            }
        }
        for (String text : Arrays.asList(" ", "../evil.zip", "dir/file.zip", "CON", "v1.zip.")) {
            invalid.add(FULL.replace("v1.zip", text));
        }
        for (String text : Arrays.asList("../evil", "dir\\\\file", "/file", "C:/file", "a//b", "NUL.dat")) {
            invalid.add(FULL.replace("level.dat", text));
            invalid.add(FULL.replace("old.dat", text));
        }
        for (String field : Arrays.asList("parentId", "baseId")) {
            for (String value : Arrays.asList("\" \"", "1", "false", "{}")) {
                invalid.add(FULL.replace("\"" + field + "\":null", "\"" + field + "\":" + value));
            }
        }
        invalid.add(FULL.replace("MANUAL", "BAD"));
        invalid.add(FULL.replace("FULL", "BAD"));
        invalid.add(FULL.replace("\"changedPaths\":[\"level.dat\"]", "\"changedPaths\":[null]"));
        invalid.add(FULL.replace("\"manifest\":{\"files\":", "\"manifest\":{\"unknown\":"));
        invalid.add(FULL.replace("\"manifest\":{\"files\":{\"level.dat\":{\"size\":12,\"modifiedTimeMillis\":34,\"sha256\":\"abc\"}}}",
            "\"manifest\":null"));
        invalid.add(FULL.replace("\"files\":{\"level.dat\":{\"size\":12,\"modifiedTimeMillis\":34,\"sha256\":\"abc\"}}",
            "\"files\":[]"));
        invalid.add(FULL.replace("\"changedPaths\":[\"level.dat\"]", "\"changedPaths\":null"));
        invalid.add(FULL.replace("\"deletedPaths\":[\"old.dat\"]", "\"deletedPaths\":{}"));
        invalid.add(FULL.replace("\"size\":12", "\"size\":-1"));
        invalid.add(FULL.replace("\"createdAt\":1", "\"createdAt\":-1"));
        for (String json : invalid) assertMatchesLegacy(json, 7);
    }

    @Test public void matchesLegacyStrictSyntaxDuplicatesAndDepth() throws Exception {
        List<String> invalid = Arrays.asList("", "null", "[]", "42", "true", "\"text\"", "{", EMPTY + "0",
            EMPTY + "{}", EMPTY + ",", "\"bad\\", "\"bad\\u123", "\"bad\\u",
            EMPTY.replace("\"worldId\"", "worldId"),
            EMPTY.replace('"', '\''), "/*comment*/" + EMPTY, EMPTY.replace("1,", "01,"),
            EMPTY.replace("1,", "+1,"), EMPTY.replace("1,", "1.,"), EMPTY.replace("[]", "[0,]"),
            EMPTY.replace("1,", "1,\"formatVersion\":1,"),
            withUnknown("{\"x\":0,\"\\u0078\":1}"), withUnknown("[{\"x\":{},\"x\":null}]"),
            FULL.replace("\"size\":12", "\"size\":12,\"s\\u0069ze\":12"));
        for (String json : invalid) for (int chunk : new int[] {1, 7, 4096}) assertMatchesLegacy(json, chunk);
        String nested = "0";
        for (int depth = 2; depth <= 130; depth++) {
            if (depth >= 127) assertMatchesLegacy(withUnknown(nested), 1);
            nested = "[" + nested + "]";
        }
    }

    @Test public void unsupportedVersionWinsSemanticsButLosesToSyntax() throws Exception {
        for (String version : Arrays.asList("4", "-2", "1073741823", "1073741824", "-1073741824", "-1073741825",
                "99999999999999999999999999999999999999999", "1.0", "1e0", "\"2\"", "null", "true")) {
            for (String json : Arrays.asList("{\"formatVersion\":" + version + "}",
                    FULL.replace("\"formatVersion\":1", "\"formatVersion\":" + version).replace("MANUAL", "bad"),
                    "{\"versions\":false,\"worldId\":null,\"formatVersion\":" + version + "}")) {
                assertMatchesLegacy(json, 2);
            }
        }
        for (String value : Arrays.asList("{\"x\":1,\"x\":2}", "[0,]", "\"bad\\x\"")) {
            assertMatchesLegacy(withUnknown(value).replace("\"formatVersion\":1", "\"formatVersion\":2"), 1);
        }
    }

    @Test public void readsV2MetadataEvenWhenFormatFollowsVersions() throws Exception {
        String label = String.join("", java.util.Collections.nCopies(80, "😀"));
        String json = withMetadata(FULL, "\"pinned\":true,\"label\":\"" + label + "\"")
            .replace("\"formatVersion\":1,", "");
        json = json.substring(0, json.length() - 1) + ",\"formatVersion\":2}";
        BackupCatalog catalog = read(new ChunkReader(json, 1), CatalogStore.MAX_INDEX_CHARS, null, null);
        assertEquals(2, catalog.getFormatVersion());
        assertEquals(label, catalog.getVersions().get(0).getLabel());
        assertTrue(catalog.getVersions().get(0).isPinned());
        final String v2 = json;
        assertEquals("worldbackup.error.catalog_version", assertThrows(BackupException.class,
            () -> loadLegacy(v2)).getTranslationKey());
    }

    @Test public void acceptsValidFormat3CasFieldsAndRejectsThemInFormat1And2() throws Exception {
        String sha = String.join("", java.util.Collections.nCopies(64, "a"));
        String v3 = FULL.replace("\"formatVersion\":1", "\"formatVersion\":3")
            .replace("\"mode\":\"FULL\"", "\"mode\":\"INCREMENTAL\"")
            .replace("\"archiveName\":\"v1.zip\"",
                "\"archiveName\":\"v1.wbsnap.gz\",\"storageFormat\":\"CAS_PACK_V1\",\"recipeSha256\":\""
                    + sha + "\",\"semanticHash\":\"" + sha + "\"");
        BackupCatalog parsed = read(new StringReader(v3), CatalogStore.MAX_INDEX_CHARS, null, null);
        assertEquals(3, parsed.getFormatVersion());
        assertTrue(parsed.getVersions().get(0).isCas());
        assertEquals(sha, parsed.getVersions().get(0).getRecipeSha256());
        assertEquals(sha, parsed.getVersions().get(0).getSemanticHash());

        String inV1 = v3.replace("\"formatVersion\":3", "\"formatVersion\":1");
        String inV2 = v3.replace("\"formatVersion\":3", "\"formatVersion\":2");
        assertEquals("worldbackup.error.catalog_corrupt", assertThrows(BackupException.class,
            () -> read(new StringReader(inV1), CatalogStore.MAX_INDEX_CHARS, null, null)).getTranslationKey());
        assertEquals("worldbackup.error.catalog_corrupt", assertThrows(BackupException.class,
            () -> read(new StringReader(inV2), CatalogStore.MAX_INDEX_CHARS, null, null)).getTranslationKey());
    }

    @Test public void keepsV1UnknownFieldCompatibilityWithoutAcceptingEffectiveMetadata() throws Exception {
        for (String extras : Arrays.asList("\"pinned\":false,\"label\":\"\"", "\"pinned\":{},\"label\":null")) {
            assertEquals(read(new StringReader(FULL), CatalogStore.MAX_INDEX_CHARS, null, null),
                read(new StringReader(withMetadata(FULL, extras)), CatalogStore.MAX_INDEX_CHARS, null, null));
        }
        for (String extras : Arrays.asList("\"pinned\":true", "\"label\":\"Named\"")) {
            assertEquals("worldbackup.error.catalog_corrupt", assertThrows(BackupException.class,
                () -> read(new StringReader(withMetadata(FULL, extras)), CatalogStore.MAX_INDEX_CHARS, null, null))
                .getTranslationKey());
        }
    }

    @Test public void rejectsInvalidV2Metadata() throws Exception {
        String v2 = FULL.replace("\"formatVersion\":1", "\"formatVersion\":2");
        String oversized = String.join("", java.util.Collections.nCopies(81, "😀"));
        for (String extras : Arrays.asList("\"pinned\":null", "\"pinned\":\"true\"", "\"label\":3",
                "\"label\":null", "\"label\":\"line\\nfeed\"", "\"label\":\"\\ud800\"",
                "\"label\":\"§cColor\"", "\"label\":\"" + oversized + "\"")) {
            assertEquals("worldbackup.error.catalog_corrupt", assertThrows(BackupException.class,
                () -> read(new StringReader(withMetadata(v2, extras)), CatalogStore.MAX_INDEX_CHARS, null, null))
                .getTranslationKey());
        }
    }

    private static String withMetadata(String json, String fields) {
        return json.replace("\"id\":\"v1\"", fields + ",\"id\":\"v1\"");
    }

    private BackupCatalog loadLegacy(String json) throws Exception {
        Path repo = temp.newFolder().toPath();
        Files.write(repo.resolve("index.json"), json.getBytes(StandardCharsets.UTF_8));
        return new LegacyCatalogStore().load(repo);
    }

    @Test public void countsUtf16CharactersIncludingUnknownAndTrailingWhitespace() throws Exception {
        for (String json : Arrays.asList(EMPTY, EMPTY.replace("World\"", "中😀\""),
                EMPTY.replace("World\"", "\\uD83D\\uDE00\""), withUnknown("\"😀\"") + " \n\t")) {
            assertEquals(read(new ChunkReader(json, 1), json.length(), null, null),
                read(new ChunkReader(json, 2), json.length(), null, null));
            assertKey("catalog_too_large", new ChunkReader(json, 7), json.length() - 1);
        }
    }

    @Test public void drainsSyntaxFailuresForSourceSizeReadAndCancellationPriority() throws Exception {
        assertKey("catalog_too_large", new CountingReader("{bad ", 1000, 7), 128);
        assertKey("catalog_too_large", new CountingReader("\"bad\\x\"", 1000, 7), 128);
        for (IOException failure : Arrays.asList(new IOException("disk"), new java.io.EOFException("source EOF"),
                new com.google.gson.stream.MalformedJsonException("source syntax-shaped I/O"))) {
            Reader source = new Reader() {
                int reads;
                @Override public int read(char[] chars, int off, int len) throws IOException {
                    if (reads++ == 0) { chars[off] = '!'; return 1; }
                    throw failure;
                }
                @Override public void close() { }
            };
            assertKey("catalog_read", source, 128);
        }
        BackupCancellation cancellation = new BackupCancellation();
        CountingReader source = new CountingReader("{bad ", 1_000_000, 7) {
            @Override public int read(char[] chars, int off, int len) {
                int count = super.read(chars, off, len);
                if (consumed > 40) cancellation.cancel();
                return count;
            }
        };
        BackupException error = assertThrows(BackupException.class,
            () -> read(source, 128, cancellation, null));
        assertEquals("worldbackup.error.cancelled", error.getTranslationKey());
        assertTrue(source.consumed < 64);
        assertKey("catalog_corrupt", new ChunkReader("{", 1), 128);
    }

    @Test public void actualUtf8ReaderPreservesDecodeFailureOverSyntax() throws Exception {
        Path repo = temp.newFolder().toPath();
        Files.write(repo.resolve("index.json"), new byte[] {'!', ' ', (byte) 0xc3, 0x28});
        BackupException old = assertThrows(BackupException.class, () -> new LegacyCatalogStore().load(repo));
        BackupException current = assertThrows(BackupException.class, () -> new CatalogStore().load(repo));
        assertEquals("worldbackup.error.catalog_read", current.getTranslationKey());
        assertEquals(old.getTranslationKey(), current.getTranslationKey());
        for (String json : Arrays.asList(EMPTY.replace("World\"", "中文😀\""),
                FULL.replace("abc", "多字节😀"))) assertMatchesLegacy(json, 1);
        // Move each multibyte sequence across the UTF-8 decoder's byte-buffer edge.
        int prefixBytes = EMPTY.indexOf("World\"");
        for (int edge : new int[] {8190, 8191, 8192, 8193}) {
            char[] padding = new char[edge - prefixBytes];
            Arrays.fill(padding, 'x');
            assertMatchesLegacy(EMPTY.replace("World\"", new String(padding) + "中😀\""), 7);
        }
    }

    @Test public void configuredLimitsMatchLegacyEvenAfterMalformedPrefixes() throws Exception {
        for (String json : Arrays.asList(EMPTY.replace("World\"", "中😀\""),
                withUnknown("\"\\uD83D\\uDE00\"") + " \n\t", "{bad " + EMPTY,
                "\"bad\\x\" " + EMPTY)) {
            Path repo = temp.newFolder().toPath();
            Files.write(repo.resolve("index.json"), json.getBytes(StandardCharsets.UTF_8));
            for (int limit : new int[] {json.length(), json.length() - 1}) {
                LegacyCatalogStore old = new LegacyCatalogStore((target, writer, guard) ->
                    AtomicFiles.write(target, writer, guard), limit);
                CatalogStore current = new CatalogStore((target, writer, guard) ->
                    AtomicFiles.write(target, writer, guard), limit);
                BackupCatalog expected = null;
                BackupException oldFailure = null;
                try { expected = old.load(repo); }
                catch (BackupException failure) { oldFailure = failure; }
                if (oldFailure == null) {
                    assertEquals(expected, current.load(repo));
                    assertEquals(expected, read(new ChunkReader(json, 1), limit, null, null));
                } else {
                    BackupException actual = assertThrows(BackupException.class, () -> current.load(repo));
                    assertEquals(oldFailure.getTranslationKey(), actual.getTranslationKey());
                    for (int chunk : new int[] {1, 2, 7, 4096}) {
                        BackupException streamed = assertThrows(BackupException.class,
                            () -> read(new ChunkReader(json, chunk), limit, null, null));
                        assertEquals(oldFailure.getTranslationKey(), streamed.getTranslationKey());
                    }
                }
            }
        }
    }

    @Test public void realDefaultLimitAcceptsExactAndRejectsNextCharacterWithoutLargeString() throws Exception {
        long padding = CatalogStore.MAX_INDEX_CHARS - EMPTY.length();
        BackupCatalog expected = BackupCatalog.empty("World1", "World");
        assertEquals(expected, read(new CountingReader(EMPTY, padding, 4096),
            CatalogStore.MAX_INDEX_CHARS, null, null));
        assertKey("catalog_too_large", new CountingReader(EMPTY, padding + 1, 4096),
            CatalogStore.MAX_INDEX_CHARS);
    }

    private void assertMatchesLegacy(String json, int chunk) throws Exception {
        Path repo = temp.newFolder().toPath();
        Files.write(repo.resolve("index.json"), json.getBytes(StandardCharsets.UTF_8));
        BackupCatalog expected = null;
        BackupException oldFailure = null;
        try { expected = new LegacyCatalogStore().load(repo); }
        catch (BackupException failure) { oldFailure = failure; }
        if (oldFailure == null) {
            assertEquals(json, expected, read(new ChunkReader(json, chunk), CatalogStore.MAX_INDEX_CHARS, null, null));
            assertEquals(json, expected, new CatalogStore().load(repo));
        } else {
            BackupException actual = assertThrows(json, BackupException.class,
                () -> read(new ChunkReader(json, chunk), CatalogStore.MAX_INDEX_CHARS, null, null));
            assertEquals(json, oldFailure.getTranslationKey(), actual.getTranslationKey());
            assertArrayEquals(json, oldFailure.getArguments(), actual.getArguments());
            for (int index = 0; index < oldFailure.getArguments().length; index++) {
                assertEquals(oldFailure.getArguments()[index].getClass(), actual.getArguments()[index].getClass());
            }
            BackupException production = assertThrows(json, BackupException.class, () -> new CatalogStore().load(repo));
            assertEquals(json, oldFailure.getTranslationKey(), production.getTranslationKey());
            assertArrayEquals(json, oldFailure.getArguments(), production.getArguments());
        }
    }

    private static void assertKey(String key, Reader source, int limit) {
        BackupException error = assertThrows(BackupException.class, () -> read(source, limit, null, null));
        assertEquals("worldbackup.error." + key, error.getTranslationKey());
    }

    private static String withUnknown(String value) {
        return EMPTY.substring(0, EMPTY.length() - 1) + ",\"unknown\":" + value + "}";
    }

    @Test
    public void rejectsOversizedFormatVersionWithoutQuadraticBigIntegerConversion() throws Exception {
        char[] digits = new char[500];
        Arrays.fill(digits, '9');
        String hugeVersion = new String(digits);
        String json = EMPTY.replace("\"formatVersion\":1", "\"formatVersion\":" + hugeVersion);

        BackupException error = assertThrows(BackupException.class,
            () -> read(new StringReader(json), CatalogStore.MAX_INDEX_CHARS, null, null));

        assertEquals("worldbackup.error.catalog_version", error.getTranslationKey());
        assertEquals(1, error.getArguments().length);
        assertTrue("Oversized formatVersion argument must be bounded for UI display",
            error.getArguments()[0].toString().length() <= 80);
    }

    private static BackupCatalog read(Reader source, int limit, BackupCancellation cancellation,
                                      CatalogStore.ParseObserver observer) throws Exception {
        return StrictCatalogReader.read(source, limit, cancellation, observer);
    }

    private static final class ChunkReader extends StringReader {
        private final int chunk;
        ChunkReader(String text, int chunk) { super(text); this.chunk = chunk; }
        @Override public int read(char[] chars, int off, int len) throws IOException {
            return super.read(chars, off, Math.min(chunk, len));
        }
    }

    private static class CountingReader extends Reader {
        final String prefix;
        final long length;
        final int chunk;
        long consumed;
        int largestRequest;
        CountingReader(String prefix, long spaces, int chunk) {
            this.prefix = prefix; this.length = prefix.length() + spaces; this.chunk = chunk;
        }
        @Override public int read(char[] chars, int off, int len) {
            largestRequest = Math.max(largestRequest, len);
            int count = (int) Math.min(Math.min(chunk, len), length - consumed);
            if (count == 0) return -1;
            for (int index = 0; index < count; index++, consumed++) {
                chars[off + index] = consumed < prefix.length() ? prefix.charAt((int) consumed) : ' ';
            }
            return count;
        }
        @Override public void close() { }
    }
}
