package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.core.BackupMode;
import com.rlcmj.worldbackup.core.BackupTrigger;
import com.rlcmj.worldbackup.core.BackupVersion;
import com.rlcmj.worldbackup.core.SnapshotManifest;
import com.rlcmj.worldbackup.storage.BackupRestorer.AvailabilityResult;
import com.rlcmj.worldbackup.storage.RepositoryStorageStats;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.junit.Assert.*;

public class BackupManagerHeaderFormatterTest {
    @Test
    public void formatsProgressiveAndCompletedStorageHeaderInChineseAndEnglish() throws Exception {
        ProgressDisplayModel.Translator zh = translator("zh_cn");
        ProgressDisplayModel.Translator en = translator("en_us");

        BackupVersion v1 = new BackupVersion("v1", 200L, BackupTrigger.MANUAL, BackupMode.INCREMENTAL,
            "v1.wbsnap.gz", null, null, true, 50L * 1024L * 1024L, 1024L, 10L,
            new SnapshotManifest(), Collections.emptyList(), Collections.emptyList());
        BackupVersion v2 = new BackupVersion("v2", 100L, BackupTrigger.SCHEDULED, BackupMode.INCREMENTAL,
            "v2.wbsnap.gz", null, null, true, 50L * 1024L * 1024L, 1024L, 10L,
            new SnapshotManifest(), Collections.emptyList(), Collections.emptyList())
            .withMetadata("Milestone", true);

        BackupListState state = BackupListState.backups(Paths.get("repo"), Arrays.asList(v1, v2))
            .withStorageStats(RepositoryStorageStats.initial(
                20L * 1024L * 1024L, 100L * 1024L * 1024L, false, 0L));

        String initialZh = BackupManagerHeaderFormatter.format(state, zh);
        assertTrue(initialZh.contains("已检查 0／2 · 普通 1 · 锁定 1"));
        assertTrue(initialZh.contains("磁盘 20.0 MiB（省 80%）"));
        assertFalse(initialZh.contains("可回收"));

        BackupListState completed = state
            .withResult(AvailabilityResult.success("v1"))
            .withResult(AvailabilityResult.success("v2"))
            .withStorageStats(RepositoryStorageStats.complete(
                20L * 1024L * 1024L, 100L * 1024L * 1024L, 4L * 1024L * 1024L, null));

        String completedZh = BackupManagerHeaderFormatter.format(completed, zh);
        assertTrue(completedZh.contains("磁盘 20.0 MiB（省 80% · 可回收 4.0 MiB）"));

        String completedEn = BackupManagerHeaderFormatter.format(completed, en);
        assertTrue(completedEn.contains("Disk 20.0 MiB (saved 80% · reclaimable 4.0 MiB)"));

        // Zero savings & zero reclaimable renders clean Disk X without empty parens
        BackupListState plain = state.withStorageStats(
            RepositoryStorageStats.complete(1024L, 512L, 0L, null));
        String plainEn = BackupManagerHeaderFormatter.format(plain, en);
        assertTrue(plainEn.endsWith("Disk 1.0 KiB"));
    }

    @Test
    public void compactEnablementStatusColorsAndLanguageParityHold() throws Exception {
        assertTrue(GuiBackupManager.compactEnabled(true, true, false, false, true, true, false));
        assertFalse("Safety mode disables compact",
            GuiBackupManager.compactEnabled(true, true, true, false, true, true, false));
        assertFalse("Unfinished load disables compact",
            GuiBackupManager.compactEnabled(true, true, false, false, true, false, false));
        assertFalse("Busy coordinator disables compact",
            GuiBackupManager.compactEnabled(true, true, false, false, true, true, true));
        assertFalse("Failed session disables compact",
            GuiBackupManager.compactEnabled(true, true, false, true, true, true, false));

        assertEquals(0x66FF66, GuiBackupManager.statusColor("gui.worldbackup.status.compact_reclaimed"));
        assertEquals(0x66FF66, GuiBackupManager.statusColor("gui.worldbackup.status.delete_success"));
        assertEquals(0x66FF66, GuiBackupManager.statusColor("gui.worldbackup.status.folder_opened"));
        assertEquals(0xFFCC66, GuiBackupManager.statusColor("gui.worldbackup.status.compacting"));
        assertEquals(0xFFCC66, GuiBackupManager.statusColor("gui.worldbackup.status.compact_clean"));
        assertEquals(0xFFCC66, GuiBackupManager.statusColor("gui.worldbackup.status.compact_blocked"));
        assertEquals(0xFF7777, GuiBackupManager.statusColor("worldbackup.error.path_escape"));

        Set<String> zhKeys = loadLangKeys("zh_cn");
        Set<String> enKeys = loadLangKeys("en_us");
        assertEquals("en_us.lang and zh_cn.lang keys must remain 100% symmetric", zhKeys, enKeys);
        assertTrue(zhKeys.contains("gui.worldbackup.open_folder"));
        assertTrue(zhKeys.contains("gui.worldbackup.compact_space"));
        assertTrue(zhKeys.contains("gui.worldbackup.status.compact_reclaimed"));
    }

    @Test
    public void openFolderVisibilityAvoidsPagerOverlapAndFallbackRepoResolverRejectsTraversal() throws Exception {
        assertFalse("Tiny 200x100 window must hide top-right openFolder so it never overlaps pager at y=24",
            GuiBackupManager.openFolderVisible(200, 100));
        assertFalse("Narrow <180 width hides openFolder",
            GuiBackupManager.openFolderVisible(179, 240));
        assertTrue("Standard 427x240 and 200x104+ show openFolder without pager overlap",
            GuiBackupManager.openFolderVisible(200, 104));
        assertTrue(GuiBackupManager.openFolderVisible(427, 240));

        java.nio.file.Path backupRoot = Paths.get("backups").toAbsolutePath().normalize();
        assertEquals(backupRoot.resolve("MyWorld"),
            GuiBackupManager.resolveSafeWorldRepository(backupRoot, "MyWorld"));
        for (String unsafe : new String[] { "../evil", "a/b", "CON", "..", "" }) {
            com.rlcmj.worldbackup.core.BackupException err = assertThrows(
                com.rlcmj.worldbackup.core.BackupException.class,
                () -> GuiBackupManager.resolveSafeWorldRepository(backupRoot, unsafe));
            assertEquals("worldbackup.error.path_escape", err.getTranslationKey());
        }
    }

    private static Set<String> loadLangKeys(String langName) throws Exception {
        Properties props = new Properties();
        try (java.io.Reader r = Files.newBufferedReader(
                Paths.get("src/main/resources/assets/worldbackup/lang/" + langName + ".lang"),
                StandardCharsets.UTF_8)) {
            props.load(r);
        }
        return props.stringPropertyNames();
    }

    private static ProgressDisplayModel.Translator translator(String langName) throws Exception {
        Map<String, String> values = new HashMap<>();
        for (String line : Files.readAllLines(
                Paths.get("src/main/resources/assets/worldbackup/lang/" + langName + ".lang"),
                StandardCharsets.UTF_8)) {
            int eq = line.indexOf('=');
            if (eq > 0 && !line.startsWith("#")) {
                values.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }
        return (key, args) -> String.format(Locale.ROOT, values.get(key), args);
    }
}
