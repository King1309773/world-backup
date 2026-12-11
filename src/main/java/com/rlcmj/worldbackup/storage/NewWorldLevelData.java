package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.DiskSpaceCheck;
import com.rlcmj.worldbackup.core.FileFingerprint;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTSizeTracker;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraftforge.common.util.Constants;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.zip.GZIPInputStream;

final class NewWorldLevelData {
    static final String FILE = "level.dat";
    static final String BACKUP_FILE = "level.dat_old";
    private static final long MAX_NBT_BYTES = 64L * 1024L * 1024L;

    private NewWorldLevelData() { }

    static FileFingerprint rename(Path world, String displayName) throws BackupException {
        Path level = world.resolve(FILE);
        NBTTagCompound root;
        try {
            try (InputStream compressed = Files.newInputStream(level, LinkOption.NOFOLLOW_LINKS);
                 DataInputStream input = new DataInputStream(new BufferedInputStream(
                     new GZIPInputStream(compressed)))) {
                root = CompressedStreamTools.read(input, new NBTSizeTracker(MAX_NBT_BYTES));
            }
            if (!root.hasKey("Data", Constants.NBT.TAG_COMPOUND)) {
                throw new IOException("Missing level.dat Data compound");
            }
            NBTTagCompound data = root.getCompoundTag("Data");
            int saveVersion = data.getInteger("version");
            if (saveVersion != 19132 && saveVersion != 19133) {
                throw new IOException("Unsupported Minecraft save version");
            }
            data.setString("LevelName", displayName);
        } catch (IOException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.new_world_level_data", failure);
        }
        try {
            SizeCounter compressed = new SizeCounter();
            CompressedStreamTools.writeCompressed(root, compressed);
            DiskSpaceCheck.require("restore", world, compressed.size);
            Path update = Files.createTempFile(world, "worldbackup-level-", ".dat");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (OutputStream output = new DigestOutputStream(
                    Files.newOutputStream(update, LinkOption.NOFOLLOW_LINKS), digest)) {
                CompressedStreamTools.writeCompressed(root, output);
            }
            FileFingerprint expected = new FileFingerprint(compressed.size,
                Files.getLastModifiedTime(update, LinkOption.NOFOLLOW_LINKS).toMillis(),
                BackupRestorer.lowercaseHex(digest.digest()));
            Files.move(update, level, StandardCopyOption.REPLACE_EXISTING);
            return expected;
        } catch (IOException | NoSuchAlgorithmException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.restore_swap", failure);
        }
    }

    private static final class SizeCounter extends OutputStream {
        private long size;

        @Override public void write(int value) { size++; }

        @Override public void write(byte[] buffer, int offset, int length) { size += length; }
    }
}
