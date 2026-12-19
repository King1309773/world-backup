package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.Assert.*;

public class CasRecipeStoreTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void writesReadsAndRejectsTamperedRecipe() throws Exception {
        Path repo = temp.newFolder("repo").toPath();
        String shaHeader = sha('a');
        String shaChunk = sha('b');
        String shaFile = sha('c');
        String shaBlock1 = sha('d');
        String shaBlock2 = sha('e');

        Map<String, CasRecipeStore.RecipeEntry> entries = new TreeMap<>();
        entries.put("level.dat", CasRecipeStore.RecipeEntry.fileBlob(123, shaFile, sha('f')));
        entries.put("large.bin", CasRecipeStore.RecipeEntry.blobList(200, sha('0'), null,
            Arrays.asList(new CasRecipeStore.BlockRef(120, shaBlock1),
                new CasRecipeStore.BlockRef(80, shaBlock2))));
        AnvilRegionCodec.RegionRecipe region = new AnvilRegionCodec.RegionRecipe(
            4, shaHeader,
            Collections.singletonList(new AnvilRegionCodec.ChunkEntry(0, 2, 2, 1000, shaChunk)),
            Collections.emptyList());
        entries.put("region/r.0.0.mca", CasRecipeStore.RecipeEntry.mcaRegion(
            4 * 4096L, sha('1'), sha('2'), region));

        CasRecipeStore.CasRecipe recipe = new CasRecipeStore.CasRecipe("world1", "v1", entries);
        CasRecipeStore.WrittenRecipe written = CasRecipeStore.write(
            repo, "v1.wbsnap.gz", recipe, new BackupCancellation());
        assertTrue(Files.isRegularFile(written.path));

        CasRecipeStore.CasRecipe loaded = CasRecipeStore.readVerified(
            repo, "v1.wbsnap.gz", written.sha256, new BackupCancellation());
        assertEquals("world1", loaded.worldId);
        assertEquals(3, loaded.entries.size());

        Set<String> blobs = CasRecipeStore.collectReferencedBlobs(loaded);
        assertTrue(blobs.containsAll(Arrays.asList(shaHeader, shaChunk, shaFile, shaBlock1, shaBlock2)));

        // Wrong expected SHA-256 must fail with archive_corrupt
        try {
            CasRecipeStore.readVerified(repo, "v1.wbsnap.gz", sha('9'), new BackupCancellation());
            fail("Expected hash mismatch failure");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.archive_corrupt", expected.getTranslationKey());
        }

        // Flip 1 byte in file on disk -> must fail
        byte[] raw = Files.readAllBytes(written.path);
        raw[raw.length - 1] ^= 0x1;
        Files.write(written.path, raw);
        try {
            CasRecipeStore.readVerified(repo, "v1.wbsnap.gz", written.sha256, new BackupCancellation());
            fail("Expected tamper failure");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.archive_corrupt", expected.getTranslationKey());
        }
    }

    private static String sha(char hexChar) {
        char[] chars = new char[64];
        Arrays.fill(chars, hexChar);
        return new String(chars);
    }
}
