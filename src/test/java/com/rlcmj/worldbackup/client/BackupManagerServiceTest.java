package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupCatalog;
import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.storage.BackupManagerService;
import com.rlcmj.worldbackup.storage.CatalogStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class BackupManagerServiceTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void deletionRejectsPinnedVersionAndLeavesIndexAndArchiveIntact() throws Exception {
        Path repo = temp.newFolder().toPath();
        BackupCatalog catalog = BackupCatalog.empty("World1", "World One", 2);
        catalog.add(version("keep", BackupMode.FULL, "keep.zip", null, null, true)
            .withMetadata("Checkpoint", true));
        Path archive = Files.write(repo.resolve("keep.zip"), new byte[] {1});
        new CatalogStore().save(repo, catalog);

        BackupException failure = assertThrows(BackupException.class,
            () -> new BackupManagerService().delete(repo, "World1", "keep"));

        assertEquals("worldbackup.error.version_pinned", failure.getTranslationKey());
        assertTrue(Files.exists(archive));
        assertEquals(catalog, new CatalogStore().load(repo));
    }

    @Test
    public void firstEditUpgradesAndClearingMetadataDoesNotDowngrade() throws Exception {
        Path repo = temp.newFolder().toPath();
        BackupCatalog catalog = BackupCatalog.empty("World1", "World One");
        catalog.add(version("target", BackupMode.FULL, "target.zip", null, null, true));
        CatalogStore store = new CatalogStore();
        store.save(repo, catalog);
        Path archive = Files.write(repo.resolve("target.zip"), new byte[] {1, 2});
        BackupManagerService manager = new BackupManagerService();

        assertEquals(1, manager.updateMetadata(repo, "World1", "target", "", false)
            .getFormatVersion());
        BackupCatalog edited = manager.updateMetadata(repo, "World1", "target", "存档😀", true);
        assertEquals(2, edited.getFormatVersion());
        assertEquals("存档😀", edited.getVersions().get(0).getLabel());
        assertTrue(edited.getVersions().get(0).isPinned());
        assertEquals(edited, store.load(repo));
        assertTrue(Arrays.equals(new byte[] {1, 2}, Files.readAllBytes(archive)));

        BackupCatalog cleared = manager.updateMetadata(repo, "World1", "target", "", false);
        assertEquals(2, cleared.getFormatVersion());
        assertEquals("", cleared.getVersions().get(0).getLabel());
        assertFalse(cleared.getVersions().get(0).isPinned());
        assertEquals(cleared, store.load(repo));
        manager.delete(repo, "World1", "target");
        assertEquals(2, store.load(repo).getFormatVersion());
        assertFalse(Files.exists(archive));
    }

    @Test
    public void overwriteMetadataEditIsRejectedBeforeCatalogUpgrade() throws Exception {
        Path repo = temp.newFolder().toPath();
        BackupCatalog catalog = BackupCatalog.empty("World1", "World One");
        catalog.add(version("latest", BackupMode.OVERWRITE, "latest.zip", null, null, true));
        CatalogStore store = new CatalogStore();
        store.save(repo, catalog);

        BackupException failure = assertThrows(BackupException.class, () ->
            new BackupManagerService().updateMetadata(repo, "World1", "latest", "Checkpoint", true));

        assertEquals("worldbackup.error.version_not_editable", failure.getTranslationKey());
        assertEquals(catalog, store.load(repo));
    }

    @Test
    public void deletionCommitsCatalogBeforeRemovingOnlyNewlyUnreachableArchive()
            throws Exception {
        Path repo = temp.newFolder("repo").toPath();
        BackupCatalog catalog = BackupCatalog.empty("World1", "World One");
        catalog.add(version("base", BackupMode.FULL, "base.zip", null, null, false));
        catalog.add(version("remove", BackupMode.INCREMENTAL, "remove.zip",
            "base", "base", true));
        catalog.add(version("keep", BackupMode.INCREMENTAL, "keep.zip",
            "base", "base", true));
        for (String archive : new String[] { "base.zip", "remove.zip", "keep.zip" }) {
            Files.write(repo.resolve(archive), new byte[] { 1 });
        }
        new CatalogStore().save(repo, catalog);

        BackupManagerService.DeleteResult result =
            new BackupManagerService().delete(repo, "World1", "remove");

        assertTrue(result.getWarnings().isEmpty());
        BackupCatalog retained = new CatalogStore().load(repo);
        assertEquals(2, retained.getVersions().size());
        assertFalse(Files.exists(repo.resolve("remove.zip")));
        assertTrue(Files.exists(repo.resolve("base.zip")));
        assertTrue(Files.exists(repo.resolve("keep.zip")));
    }

    @Test
    public void mismatchedCatalogIdentityRejectsLoadAndDeleteWithoutChangingRepository()
            throws Exception {
        Path repo = temp.newFolder("mismatched-repo").toPath();
        BackupCatalog catalog = BackupCatalog.empty("OtherWorld", "Other World");
        catalog.add(version("remove", BackupMode.FULL, "remove.zip",
            null, null, true));
        Path archive = repo.resolve("remove.zip");
        Files.write(archive, new byte[] { 1, 2, 3 });
        Path sentinelDirectory = Files.createDirectory(repo.resolve("keep-directory"));
        Path sentinelFile = Files.write(sentinelDirectory.resolve("keep.dat"),
            new byte[] { 4 });
        new CatalogStore().save(repo, catalog);
        byte[] originalIndex = Files.readAllBytes(repo.resolve("index.json"));

        BackupManagerService service = new BackupManagerService();
        com.rlcmj.worldbackup.core.BackupException loadFailure = assertThrows(
            com.rlcmj.worldbackup.core.BackupException.class,
            () -> service.load(repo, "SelectedWorld"));
        assertEquals("worldbackup.error.catalog_mismatch",
            loadFailure.getTranslationKey());

        com.rlcmj.worldbackup.core.BackupException deleteFailure = assertThrows(
            com.rlcmj.worldbackup.core.BackupException.class,
            () -> service.delete(repo, "SelectedWorld", "remove"));
        assertEquals("worldbackup.error.catalog_mismatch",
            deleteFailure.getTranslationKey());
        assertTrue(Files.exists(archive));
        assertTrue(Files.exists(sentinelDirectory));
        assertTrue(Files.exists(sentinelFile));
        assertTrue(Arrays.equals(originalIndex,
            Files.readAllBytes(repo.resolve("index.json"))));
        assertEquals(catalog, new CatalogStore().load(repo));
    }

    @Test
    public void backupDestructiveStateRequiresValidatedCatalogIdentity() {
        assertFalse(GuiBackupManager.backupDestructiveEnabled(false, true, false, true));
        assertFalse(GuiBackupManager.backupDestructiveEnabled(true, false, false, true));
        assertTrue(GuiBackupManager.backupDestructiveEnabled(true, true, false, true));
        assertFalse(GuiBackupManager.backupDestructiveEnabled(true, true, true, true));
        assertFalse(GuiBackupManager.backupDestructiveEnabled(true, true, false, false));
        assertFalse(GuiBackupManager.managerNavigationEnabled(true));
        assertTrue(GuiBackupManager.managerNavigationEnabled(false));
    }

    @Test public void checkedRowCanRestoreBeforeGlobalCompletionButEverySafetyGateStillApplies() {
        assertTrue(GuiBackupManager.backupRestoreEnabled(true, true, false, true, false));
        assertFalse(GuiBackupManager.backupRestoreEnabled(false, true, false, true, false));
        assertFalse(GuiBackupManager.backupRestoreEnabled(true, false, false, true, false));
        assertFalse(GuiBackupManager.backupRestoreEnabled(true, true, true, true, false));
        assertFalse(GuiBackupManager.backupRestoreEnabled(true, true, false, false, false));
        assertFalse(GuiBackupManager.backupRestoreEnabled(true, true, false, true, true));
        assertFalse("delete still needs full success", GuiBackupManager.backupDestructiveEnabled(true, true, false, false));
    }

    @Test public void progressiveCountAndInterruptedRowMessagesHaveLanguageParityAndBothCounts() throws Exception {
        java.util.Set<String> expected = null;
        for (String language : new String[] {"en_us", "zh_cn"}) {
            java.util.Properties values = new java.util.Properties();
            try (java.io.Reader reader = Files.newBufferedReader(Paths.get("src/main/resources/assets/worldbackup/lang/" + language + ".lang"), StandardCharsets.UTF_8)) {
                values.load(reader);
            }
            assertTrue(values.getProperty("gui.worldbackup.status.checked").matches(".*%s.*%s.*"));
            assertFalse(values.getProperty("gui.worldbackup.status.interrupted").isEmpty());
            java.util.Set<String> actual = values.stringPropertyNames();
            if (expected == null) expected = actual; else assertEquals(expected, actual);
        }
    }

    @Test
    public void backgroundCatalogMemoryFailureUsesSafeLocalizedMessage() {
        assertEquals("worldbackup.error.catalog_too_large",
            GuiBackupManager.errorKey(new OutOfMemoryError("catalog")));
    }

    @Test
    public void localizedBackupFailurePreservesRecoveryPathArgument() {
        Path recovery = temp.getRoot().toPath().resolve("restore-safety/World-1");
        BackupException failure = new BackupException(
            "worldbackup.error.restore_rollback", new IOException("rollback failed"),
            recovery.toString());

        String formatted = BackupErrorFormatter.format(failure,
            (key, arguments) -> key + "|" + arguments[0]);

        assertEquals("worldbackup.error.restore_rollback|" + recovery, formatted);
        assertEquals(recovery.toString(), BackupErrorFormatter.arguments(failure)[0]);
        assertEquals(recovery.toString(), GuiBackupManager.errorArguments(failure)[0]);
    }

    @Test
    public void rollbackWithoutVerifiedRecoveryPathUsesSafeFallbackMessage() {
        BackupException failure = new BackupException(
            "worldbackup.error.restore_rollback", new IOException("rollback failed"));

        assertEquals("worldbackup.error.restore_rollback_unknown",
            BackupErrorFormatter.format(failure, (key, arguments) -> key));
    }

    @Test
    public void languageFilesDescribeReservedPathRollbackRecoveryAndConfirmationOrder()
            throws Exception {
        for (String language : new String[] { "en_us.lang", "zh_cn.lang" }) {
            String text = new String(Files.readAllBytes(Paths.get(
                "src/main/resources/assets/worldbackup/lang/" + language)),
                StandardCharsets.UTF_8);
            assertTrue(text.contains("worldbackup.error.backup_path_reserved="));
            assertTrue(text.matches("(?s).*worldbackup\\.error\\.restore_rollback=[^\\r\\n]*%s.*"));
            assertTrue(text.matches("(?s).*gui\\.worldbackup\\.confirm_restore\\.message="
                + "[^\\r\\n]*%s[^\\r\\n]*%s.*"));
        }
    }

    @Test
    public void restoreConfirmationFormatsTimeBeforeWorldFolder() {
        String formatted = RestoreConfirmationFormatter.format("2026-10-14 10:30",
            "MyWorld", (key, arguments) -> key + "|" + arguments[0] + "|"
                + arguments[1]);

        assertEquals("gui.worldbackup.confirm_restore.message|2026-10-14 10:30|MyWorld",
            formatted);
    }

    @Test
    public void catalogLoadDoesNotReadOrHashArchivePayloads() throws Exception {
        Path repo = temp.newFolder("catalog-only-load").toPath();
        BackupCatalog catalog = BackupCatalog.empty("World1", "World One");
        catalog.add(version("visible", BackupMode.FULL, "missing.zip",
            null, null, true));
        new CatalogStore().save(repo, catalog);

        BackupCatalog loaded = new BackupManagerService().load(repo, "World1");

        assertEquals(catalog, loaded);
        assertFalse(Files.exists(repo.resolve("missing.zip")));
    }

    @Test
    public void sanitizeDisplayTextStripsFormattingControlBidiAndTruncatesLongStrings() {
        String crafted = "§4Evil\u202EWorld\nName\uD800";
        assertEquals("EvilWorldName", BackupErrorFormatter.sanitizeDisplayText(crafted));
        String formatted = BackupErrorFormatter.format("worldbackup.error.archive_corrupt",
            new Object[] {"§kbad\u202E.zip"}, (key, args) -> key + "|" + args[0]);
        assertEquals("worldbackup.error.archive_corrupt_named|bad.zip", formatted);
    }

    private static BackupVersion version(String id, BackupMode mode, String archive,
                                         String parent, String base, boolean visible) {
        return new BackupVersion(id, 1L, BackupTrigger.MANUAL, mode, archive,
            parent, base, visible, 1L, 1L, 1L, new SnapshotManifest(),
            Collections.emptyList(), Collections.emptyList());
    }
}
