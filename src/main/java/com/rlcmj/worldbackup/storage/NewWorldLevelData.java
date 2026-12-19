package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupException;
import com.rlcmj.worldbackup.core.DiskSpaceCheck;
import com.rlcmj.worldbackup.core.FileFingerprint;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTSizeTracker;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraftforge.common.util.Constants;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.zip.GZIPInputStream;

final class NewWorldLevelData {
    static final String FILE = "level.dat";
    static final String BACKUP_FILE = "level.dat_old";
    private static final long MAX_NBT_BYTES = 64L * 1024L * 1024L;

    interface LevelDataCodec {
        byte[] renameLevelName(InputStream compressedLevelDat, String displayName, long maxBytes)
            throws IOException;
    }

    private static final LevelDataCodec MINECRAFT_NBT_CODEC = NewWorldLevelData::renameMinecraftNbt;

    private NewWorldLevelData() { }

    static FileFingerprint rename(Path world, String displayName) throws BackupException {
        return rename(world, displayName, MINECRAFT_NBT_CODEC);
    }

    static FileFingerprint rename(Path world, String displayName, LevelDataCodec codec)
            throws BackupException {
        Path level = world.resolve(FILE);
        byte[] compressedBytes;
        try {
            if (Files.size(level) > MAX_NBT_BYTES) {
                throw new IOException("Compressed level.dat exceeds size limit");
            }
            try (InputStream compressed = Files.newInputStream(level, LinkOption.NOFOLLOW_LINKS)) {
                compressedBytes = codec.renameLevelName(compressed, displayName, MAX_NBT_BYTES);
            }
        } catch (IOException | RuntimeException | OutOfMemoryError failure) {
            throw new BackupException("worldbackup.error.new_world_level_data", failure);
        }
        Path update = null;
        try {
            DiskSpaceCheck.require("restore", world, compressedBytes.length);
            update = Files.createTempFile(world, "worldbackup-level-", ".dat");
            try (OutputStream output = Files.newOutputStream(update, LinkOption.NOFOLLOW_LINKS)) {
                output.write(compressedBytes);
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            FileFingerprint expected = new FileFingerprint(compressedBytes.length,
                Files.getLastModifiedTime(update, LinkOption.NOFOLLOW_LINKS).toMillis(),
                ArchiveStore.lowercaseHex(digest.digest(compressedBytes)));
            Files.move(update, level, StandardCopyOption.REPLACE_EXISTING);
            update = null;
            return expected;
        } catch (IOException | NoSuchAlgorithmException | RuntimeException failure) {
            throw new BackupException("worldbackup.error.restore_swap", failure);
        } finally {
            if (update != null) {
                try {
                    Files.deleteIfExists(update);
                } catch (IOException suppressed) {
                    // Best-effort temp file cleanup on failed rename.
                }
            }
        }
    }

    static NBTTagCompound readBoundedGzipNbt(InputStream compressed, long maxBytes)
            throws IOException {
        NBTSizeTracker tracker = new NBTSizeTracker(maxBytes) {
            @Override
            public void read(long bits) {
                if (bits < 0L) {
                    throw new RuntimeException("NBT size counter overflow");
                }
                super.read(bits);
            }
        };
        try (InputStream bounded = new BoundedInputStream(new GZIPInputStream(compressed),
                 maxBytes);
             DataInputStream input = new DataInputStream(new BufferedInputStream(bounded))) {
            return CompressedStreamTools.read(input, tracker);
        }
    }

    static long maxNbtBytes() {
        return MAX_NBT_BYTES;
    }

    private static byte[] renameMinecraftNbt(InputStream compressed, String displayName,
            long maxBytes) throws IOException {
        NBTTagCompound root = readBoundedGzipNbt(compressed, maxBytes);
        if (!root.hasKey("Data", Constants.NBT.TAG_COMPOUND)) {
            throw new IOException("Missing level.dat Data compound");
        }
        NBTTagCompound data = root.getCompoundTag("Data");
        int saveVersion = data.getInteger("version");
        if (saveVersion != 19132 && saveVersion != 19133) {
            throw new IOException("Unsupported Minecraft save version");
        }
        data.setString("LevelName", displayName);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream(4096);
        CompressedStreamTools.writeCompressed(root, encoded);
        return encoded.toByteArray();
    }

    private static final class BoundedInputStream extends InputStream {
        private final InputStream delegate;
        private final long maxBytes;
        private long totalRead;

        BoundedInputStream(InputStream delegate, long maxBytes) {
            this.delegate = delegate;
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            int value = delegate.read();
            if (value >= 0 && ++totalRead > maxBytes) {
                throw new IOException("Decompressed level.dat exceeds size limit");
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = delegate.read(buffer, offset, length);
            if (count > 0) {
                totalRead += count;
                if (totalRead > maxBytes) {
                    throw new IOException("Decompressed level.dat exceeds size limit");
                }
            }
            return count;
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }
}
