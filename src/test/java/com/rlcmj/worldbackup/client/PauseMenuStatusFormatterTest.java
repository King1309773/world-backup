package com.rlcmj.worldbackup.client;

import com.rlcmj.worldbackup.progress.OperationProgress;
import com.rlcmj.worldbackup.progress.ProgressKind;
import com.rlcmj.worldbackup.progress.ProgressStage;
import com.rlcmj.worldbackup.progress.ProgressUnit;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PauseMenuStatusFormatterTest {
    @Test
    public void formatsCountdownWithCeilingSecondsAndPausedLabelInBothLanguages() throws Exception {
        assertEquals("00:00", PauseMenuStatusFormatter.formatClockMmSs(0L));
        assertEquals("00:01", PauseMenuStatusFormatter.formatClockMmSs(1L));
        assertEquals("00:01", PauseMenuStatusFormatter.formatClockMmSs(1_000_000_000L));
        long fourteenMinTwentyFourPointOneSec =
            TimeUnit.MINUTES.toNanos(14) + TimeUnit.SECONDS.toNanos(24) + 100_000_000L;
        assertEquals("14:25", PauseMenuStatusFormatter.formatClockMmSs(fourteenMinTwentyFourPointOneSec));
        assertEquals("120:00", PauseMenuStatusFormatter.formatClockMmSs(TimeUnit.MINUTES.toNanos(120)));

        ProgressDisplayModel.Translator zh = translator("zh_cn");
        ProgressDisplayModel.Translator en = translator("en_us");

        String zhArmed = PauseMenuStatusFormatter.format(true, fourteenMinTwentyFourPointOneSec, null, 0L, zh);
        assertEquals("世界备份 · 下次定时 14:25（已暂停） · 本次会话尚未备份", zhArmed);

        String enOff = PauseMenuStatusFormatter.format(false, fourteenMinTwentyFourPointOneSec, null, 0L, en);
        assertEquals("World Backup · Scheduled off · No backup this session", enOff);

        String zhOff = PauseMenuStatusFormatter.format(false, -1L, null, 0L, zh);
        assertEquals("世界备份 · 定时备份已关闭 · 本次会话尚未备份", zhOff);

        String zhUnarmed = PauseMenuStatusFormatter.format(true, -1L, null, 0L, zh);
        assertEquals("世界备份 · 定时备份准备中 · 本次会话尚未备份", zhUnarmed);

        String enUnarmed = PauseMenuStatusFormatter.format(true, -1L, null, 0L, en);
        assertEquals("World Backup · Scheduled ready · No backup this session", enUnarmed);
    }

    @Test
    public void formatsNoSessionBackupRunningAndRelativeCompletedAgesAcrossWraparound() throws Exception {
        ProgressDisplayModel.Translator zh = translator("zh_cn");
        ProgressDisplayModel.Translator en = translator("en_us");

        long base = Long.MAX_VALUE - TimeUnit.SECONDS.toNanos(30);
        AtomicLong clock = new AtomicLong(base);
        OperationProgress running = new OperationProgress(ProgressKind.BACKUP, clock::get);
        running.begin(ProgressStage.ARCHIVE_WRITE, ProgressUnit.BYTES, 100);
        String runningLine = PauseMenuStatusFormatter.format(true, TimeUnit.SECONDS.toNanos(60),
            running.snapshot(), base + TimeUnit.SECONDS.toNanos(5), zh);
        assertTrue(runningLine.contains("下次定时 01:00（已暂停）"));
        assertTrue(runningLine.contains("当前正在备份…"));

        // Succeeded 15s ago across Long.MAX_VALUE wraparound -> "刚刚（已完成）"
        clock.set(base + TimeUnit.SECONDS.toNanos(10));
        running.succeed();
        long finished = running.snapshot().getFinishedNanos();
        String justNow = PauseMenuStatusFormatter.format(true, TimeUnit.MINUTES.toNanos(5),
            running.snapshot(), finished + TimeUnit.SECONDS.toNanos(15), zh);
        assertEquals("世界备份 · 下次定时 05:00（已暂停） · 上次：刚刚（已完成）", justNow);

        // Skipped 6m ago across wraparound -> "6 分钟前（无变动已跳过）"
        OperationProgress skipped = new OperationProgress(ProgressKind.BACKUP, clock::get);
        skipped.skip();
        String sixMinZh = PauseMenuStatusFormatter.format(true, TimeUnit.MINUTES.toNanos(14),
            skipped.snapshot(), clock.get() + TimeUnit.MINUTES.toNanos(6), zh);
        assertEquals("世界备份 · 下次定时 14:00（已暂停） · 上次：6 分钟前（无变动已跳过）", sixMinZh);

        // Failed 2h ago in English -> "2 h ago (Failed)"
        OperationProgress failed = new OperationProgress(ProgressKind.BACKUP, clock::get);
        failed.fail();
        String twoHoursEn = PauseMenuStatusFormatter.format(false, -1L,
            failed.snapshot(), clock.get() + TimeUnit.HOURS.toNanos(2), en);
        assertEquals("World Backup · Scheduled off · Last: 2 h ago (Failed)", twoHoursEn);

        // AFK-paused scheduled countdown variant
        String afkZh = PauseMenuStatusFormatter.format(true, TimeUnit.MINUTES.toNanos(12), true,
            null, 0L, zh);
        assertEquals("世界备份 · 下次定时 12:00（挂机暂停） · 本次会话尚未备份", afkZh);
        String afkEn = PauseMenuStatusFormatter.format(true, TimeUnit.MINUTES.toNanos(12), true,
            null, 0L, en);
        assertEquals("World Backup · Next 12:00 (AFK paused) · No backup this session", afkEn);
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
