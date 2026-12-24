package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackgroundIoLimiter;
import com.rlcmj.worldbackup.core.BackupCancellation;
import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.CompressionProfile;
import com.rlcmj.worldbackup.core.FileFingerprint;
import com.rlcmj.worldbackup.core.SnapshotManifest;

import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

/** Test helper in storage package for constructing minimal CAS repositories across packages. */
public final class PackStoreTestHelper {
    private PackStoreTestHelper() { }

    public static String writeCasFixture(Path repo, String worldId, String versionId,
                                         byte[] liveBytes, byte[] deadBytes) throws Exception {
        String shaLive = PackStore.sha256Hex(liveBytes);
        String shaDead = PackStore.sha256Hex(deadBytes);
        try (PackStore.PackWriteSession w = PackStore.openWriter(repo, PackStore.PackIndex.empty(),
                CompressionProfile.BALANCED, new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w.putIfAbsent(shaLive, liveBytes, PackStore.KIND_CHUNK, false);
            w.putIfAbsent(shaDead, deadBytes, PackStore.KIND_CHUNK, false);
            w.commit();
        }
        Map<String, CasRecipeStore.RecipeEntry> entries = new TreeMap<>();
        entries.put("a.dat", CasRecipeStore.RecipeEntry.fileBlob(liveBytes.length, shaLive, null));
        String recipeName = versionId + ".wbsnap.gz";
        CasRecipeStore.WrittenRecipe written = CasRecipeStore.write(repo, recipeName,
            new CasRecipeStore.CasRecipe(worldId, versionId, entries), new BackupCancellation());
        SnapshotManifest manifest = new SnapshotManifest();
        manifest.put("a.dat", new FileFingerprint(liveBytes.length, 0L, shaLive));
        BackupCatalog catalog = BackupCatalog.empty(worldId, worldId, BackupCatalog.CAS_FORMAT_VERSION);
        catalog.add(BackupVersion.cas(versionId, 1000L, BackupTrigger.MANUAL, recipeName,
            liveBytes.length, written.bytes, 1L, manifest, written.sha256, null));
        new CatalogStore().save(repo, catalog);
        return shaLive;
    }

    public static void appendSecondCasVersion(Path repo, String worldId, String versionId,
                                              byte[] newLiveBytes) throws Exception {
        String shaNew = PackStore.sha256Hex(newLiveBytes);
        PackStore.PackIndex existing = PackStore.openIndex(repo, new BackupCancellation());
        try (PackStore.PackWriteSession w = PackStore.openWriter(repo, existing,
                CompressionProfile.BALANCED, new BackupCancellation(), BackgroundIoLimiter.unlimited())) {
            w.putIfAbsent(shaNew, newLiveBytes, PackStore.KIND_CHUNK, false);
            w.commit();
        }
        Map<String, CasRecipeStore.RecipeEntry> entries = new TreeMap<>();
        entries.put("b.dat", CasRecipeStore.RecipeEntry.fileBlob(newLiveBytes.length, shaNew, null));
        String recipeName = versionId + ".wbsnap.gz";
        CasRecipeStore.WrittenRecipe written = CasRecipeStore.write(repo, recipeName,
            new CasRecipeStore.CasRecipe(worldId, versionId, entries), new BackupCancellation());
        SnapshotManifest manifest = new SnapshotManifest();
        manifest.put("b.dat", new FileFingerprint(newLiveBytes.length, 0L, shaNew));
        CatalogStore store = new CatalogStore();
        BackupCatalog current = store.load(repo);
        BackupCatalog updated = BackupCatalog.empty(current.getWorldId(), current.getDisplayName(),
            current.getFormatVersion());
        for (BackupVersion v : current.getVersions()) updated.add(v);
        updated.add(BackupVersion.cas(versionId, 2000L, BackupTrigger.SCHEDULED, recipeName,
            newLiveBytes.length, written.bytes, 1L, manifest, written.sha256, null));
        store.save(repo, updated);
    }
}
