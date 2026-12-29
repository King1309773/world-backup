package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class RestoredTreeVerifierReparseTest {
    private static final int REPARSE_FLAG = 0x400;

    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void rejectsWindowsReparsePointsAcrossDirectoryAndFileGuards() throws Exception {
        Path root = temp.newFolder("root").toPath().toRealPath();
        Path subDir = Files.createDirectory(root.resolve("world"));
        Path index = root.resolve("index.json");
        Files.write(index, "{}".getBytes(StandardCharsets.UTF_8));
        Path archive = root.resolve("20261229-120000-000-abcdef01-full.zip");
        Files.write(archive, new byte[] { 1, 2, 3 });

        RestoredTreeVerifier.DosAttributeReader flagSubDir = p ->
            p.toAbsolutePath().normalize().equals(subDir) ? REPARSE_FLAG : 0;
        RestoredTreeVerifier.DosAttributeReader flagIndex = p ->
            p.toAbsolutePath().normalize().equals(index) ? REPARSE_FLAG : 0;
        RestoredTreeVerifier.DosAttributeReader flagArchive = p ->
            p.toAbsolutePath().normalize().equals(archive) ? REPARSE_FLAG : 0;

        try {
            RestoredTreeVerifier.requireDirectory(subDir, flagSubDir);
            fail("requireDirectory must reject 0x400 reparse directory");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.path_escape", expected.getTranslationKey());
        }

        try {
            RestoredTreeVerifier.createSafeDirectory(root, "world", flagSubDir);
            fail("createSafeDirectory must reject existing 0x400 reparse directory");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.path_escape", expected.getTranslationKey());
        }

        try {
            RestoredTreeVerifier.validateWorldTarget(subDir, flagSubDir);
            fail("validateWorldTarget must reject 0x400 reparse directory");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.path_escape", expected.getTranslationKey());
        }

        try {
            RestoredTreeVerifier.validateCatalogFile(root, flagIndex);
            fail("validateCatalogFile must reject 0x400 reparse index.json");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.path_escape", expected.getTranslationKey());
        }

        try {
            RestoredTreeVerifier.resolveArchive(root, archive.getFileName().toString(), flagArchive);
            fail("resolveArchive must reject 0x400 reparse archive file");
        } catch (BackupException expected) {
            assertEquals("worldbackup.error.path_escape", expected.getTranslationKey());
        }
    }

    @Test public void deleteTreeDoesNotDescendIntoReparseSubdirectoryOrRoot() throws Exception {
        Path container = temp.newFolder("tree").toPath().toRealPath();
        Path normalFile = container.resolve("normal.txt");
        Files.write(normalFile, "ok".getBytes(StandardCharsets.UTF_8));
        Path junction = Files.createDirectory(container.resolve("junction"));
        Path victim = junction.resolve("precious.txt");
        Files.write(victim, "keep-me".getBytes(StandardCharsets.UTF_8));

        RestoredTreeVerifier.DosAttributeReader flagJunction = p ->
            p.toAbsolutePath().normalize().equals(junction) ? REPARSE_FLAG : 0;

        boolean threwNonEmpty = false;
        try {
            RestoredTreeVerifier.deleteTree(container, flagJunction);
        } catch (DirectoryNotEmptyException expectedOnSimulatedNonEmptyDir) {
            threwNonEmpty = true;
        }

        assertTrue("Expected deleteTree to attempt direct unlink on reparse dir without descending",
            threwNonEmpty);
        assertTrue("Child inside reparse directory must NEVER be deleted", Files.exists(victim));

        // Also test root itself flagged as reparse
        boolean rootThrewNonEmpty = false;
        try {
            RestoredTreeVerifier.deleteTree(junction, flagJunction);
        } catch (DirectoryNotEmptyException expectedOnSimulatedNonEmptyDir) {
            rootThrewNonEmpty = true;
        }
        assertTrue(rootThrewNonEmpty);
        assertTrue("Child inside reparse root must NEVER be deleted", Files.exists(victim));

        // And when reparse node is directly removable (empty dir simulating a real OS junction),
        // deleteTree unlinks it and removes the rest of the tree cleanly.
        Files.delete(victim);
        RestoredTreeVerifier.deleteTree(container, flagJunction);
        assertFalse(Files.exists(container));
        assertFalse(Files.exists(normalFile));
    }

    @Test public void failsClosedWhenDosAttributesReturnsNullOrNonNumber() throws Exception {
        Path root = temp.newFolder("non-number-dos").toPath().toRealPath();
        Path file = Files.write(root.resolve("sample.dat"), new byte[] { 1, 2, 3 });

        assertTrue("Null dos:attributes response must fail closed as reparse",
            RestoredTreeVerifier.isWindowsReparsePoint(file, p -> null));
        assertTrue("Non-Number dos:attributes response must fail closed as reparse",
            RestoredTreeVerifier.isWindowsReparsePoint(file, p -> "not-a-number"));
        assertFalse("UnsupportedOperationException indicates non-DOS filesystem and must return false",
            RestoredTreeVerifier.isWindowsReparsePoint(file, p -> {
                throw new UnsupportedOperationException("no dos view");
            }));
    }
}
