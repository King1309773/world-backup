package com.rlcmj.worldbackup.client;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class RestoreConfirmationFormatterTest {
    @Test
    public void sanitizesFormattingCodesAndControlCharactersInWorldFolder() {
        String formatted = RestoreConfirmationFormatter.format(
            "2026-12-29 12:00",
            "\u00A7cEvil\nWorld\u0007",
            (key, args) -> key + "|" + args[0] + "|" + args[1]);
        assertFalse("Must strip Minecraft formatting codes", formatted.contains("\u00A7"));
        assertFalse("Must strip newlines", formatted.contains("\n"));
        assertEquals("gui.worldbackup.confirm_restore.message|2026-12-29 12:00|EvilWorld", formatted);

        String newWorld = RestoreConfirmationFormatter.formatNewWorld(
            "2026-12-29 12:00",
            "\u00A74Bad\r\nName\u0007",
            (key, args) -> key + "|" + args[0] + "|" + args[1]);
        assertEquals("gui.worldbackup.confirm_new_world.message|2026-12-29 12:00|BadName", newWorld);

        String conflict = RestoreConfirmationFormatter.formatConflict(
            "\u00A7eDup\tWorld",
            (key, args) -> key + "|" + args[0]);
        assertEquals("worldbackup.error.new_world_exists|DupWorld", conflict);
    }
}
