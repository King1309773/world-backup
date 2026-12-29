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
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.zip.GZIPInputStream;

final class NewWorldLevelData {
    static final String FILE = "level.dat";
    static final String BACKUP_FILE = "level.dat_old";
    private static final long MAX_NBT_BYTES = 64L * 1024L * 1024L;
    private static final int IO_BUFFER_BYTES = 65536;

    interface LevelDataCodec {
        byte[] renameLevelName(InputStream compressedLevelDat, String displayName, long maxBytes)
            throws IOException;
    }

    private static final LevelDataCodec MINECRAFT_NBT_CODEC = NewWorldLevelData::renameMinecraftNbt;

    private NewWorldLevelData() { }

    static FileFingerprint rename(Path world, String displayName) throws BackupException {
        return rename(world, displayName, MINECRAFT_NBT_CODEC, RestoredTreeVerifier.DEFAULT_DOS_READER);
    }

    static FileFingerprint rename(Path world, String displayName, LevelDataCodec codec)
            throws BackupException {
        return rename(world, displayName, codec, RestoredTreeVerifier.DEFAULT_DOS_READER);
    }

    static FileFingerprint rename(Path world, String displayName, LevelDataCodec codec,
                                  RestoredTreeVerifier.DosAttributeReader dosReader)
            throws BackupException {
        Path realWorld = RestoredTreeVerifier.requireDirectory(world, dosReader);
        Path level = realWorld.resolve(FILE).normalize();
        RestoredTreeVerifier.requireDirectChild(realWorld, level, FILE);
        byte[] compressedBytes;
        try {
            BasicFileAttributes before = requireSafeRegularChild(realWorld, level, dosReader);
            if (before.size() > MAX_NBT_BYTES) {
                throw new IOException("Compressed level.dat exceeds size limit");
            }
            try (InputStream compressed = Files.newInputStream(level, LinkOption.NOFOLLOW_LINKS)) {
                compressedBytes = codec.renameLevelName(compressed, displayName, MAX_NBT_BYTES);
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException | OutOfMemoryError failure) {
            throw new BackupException("worldbackup.error.new_world_level_data", failure);
        }
        Path update = null;
        try {
            RestoredTreeVerifier.requireDirectory(realWorld, dosReader);
            DiskSpaceCheck.require("restore", realWorld, compressedBytes.length);
            update = Files.createTempFile(realWorld, "worldbackup-level-", ".dat");
            requireSafeRegularChild(realWorld, update, dosReader);
            try (OutputStream output = Files.newOutputStream(update, LinkOption.NOFOLLOW_LINKS)) {
                output.write(compressedBytes);
            }
            requireSafeRegularChild(realWorld, update, dosReader);
            requireSafeRegularChild(realWorld, level, dosReader);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            FileFingerprint expected = new FileFingerprint(compressedBytes.length,
                Files.getLastModifiedTime(update, LinkOption.NOFOLLOW_LINKS).toMillis(),
                ArchiveStore.lowercaseHex(digest.digest(compressedBytes)));
            try {
                Files.move(update, level, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(update, level, StandardCopyOption.REPLACE_EXISTING);
            }
            update = null;
            return expected;
        } catch (BackupException failure) {
            throw failure;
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

    private static BasicFileAttributes requireSafeRegularChild(
            Path realWorld, Path candidate, RestoredTreeVerifier.DosAttributeReader dosReader)
            throws IOException, BackupException {
        BasicFileAttributes attrs = Files.readAttributes(candidate,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther()
                || RestoredTreeVerifier.isWindowsReparsePoint(candidate, dosReader)
                || !candidate.toRealPath().getParent().equals(realWorld)) {
            throw RestoredTreeVerifier.pathEscape(candidate);
        }
        return attrs;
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
        try (InputStream bounded = new BoundedInputStream(
                 new GZIPInputStream(compressed, IO_BUFFER_BYTES), maxBytes);
             DataInputStream input = new DataInputStream(
                 new BufferedInputStream(bounded, IO_BUFFER_BYTES))) {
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
