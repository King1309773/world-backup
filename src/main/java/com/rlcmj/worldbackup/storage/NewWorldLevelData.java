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
import java.nio.file.StandardOpenOption;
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
        BasicFileAttributes before;
        byte[] compressedBytes;
        try {
            before = requireSafeRegularChild(realWorld, level, dosReader);
            if (before.size() > MAX_NBT_BYTES) {
                throw new IOException("Compressed level.dat exceeds size limit");
            }
            try (InputStream raw = Files.newInputStream(level, StandardOpenOption.READ,
                    LinkOption.NOFOLLOW_LINKS);
                 InputStream boundedCompressed = new BoundedInputStream(raw, MAX_NBT_BYTES)) {
                compressedBytes = codec.renameLevelName(boundedCompressed, displayName, MAX_NBT_BYTES);
            }
            BasicFileAttributes afterRead = requireSafeRegularChild(realWorld, level, dosReader);
            if (!sameFileState(before, afterRead)) {
                throw new IOException("level.dat changed while reading");
            }
        } catch (BackupException failure) {
            throw failure;
        } catch (IOException | RuntimeException | OutOfMemoryError failure) {
            throw new BackupException("worldbackup.error.new_world_level_data", failure);
        }
        Path update = null;
        Throwable primaryFailure = null;
        try {
            RestoredTreeVerifier.requireDirectory(realWorld, dosReader);
            DiskSpaceCheck.require("restore", realWorld, compressedBytes.length);
            update = Files.createTempFile(realWorld, "worldbackup-level-", ".dat");
            BasicFileAttributes updateCreated = requireSafeRegularChild(realWorld, update, dosReader);
            try (OutputStream output = Files.newOutputStream(update, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                output.write(compressedBytes);
            }
            BasicFileAttributes updateWritten = requireSafeRegularChild(realWorld, update, dosReader);
            if (!RestoredTreeVerifier.sameIdentity(updateCreated, updateWritten)
                    || updateWritten.size() != compressedBytes.length) {
                throw new IOException("Temporary level.dat changed before swap");
            }
            BasicFileAttributes levelBeforeMove = requireSafeRegularChild(realWorld, level, dosReader);
            if (!sameFileState(before, levelBeforeMove)) {
                throw new IOException("level.dat changed before swap");
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            FileFingerprint expected = new FileFingerprint(compressedBytes.length,
                updateWritten.lastModifiedTime().toMillis(),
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
            primaryFailure = failure;
            throw failure;
        } catch (IOException | NoSuchAlgorithmException | RuntimeException failure) {
            BackupException wrapped = new BackupException("worldbackup.error.restore_swap", failure);
            primaryFailure = wrapped;
            throw wrapped;
        } finally {
            if (update != null) {
                try {
                    Files.deleteIfExists(update);
                } catch (IOException suppressed) {
                    if (primaryFailure != null) {
                        primaryFailure.addSuppressed(suppressed);
                    }
                }
            }
        }
    }

    private static BasicFileAttributes requireSafeRegularChild(
            Path realWorld, Path candidate, RestoredTreeVerifier.DosAttributeReader dosReader)
            throws IOException, BackupException {
        Path normalized = candidate.toAbsolutePath().normalize();
        if (!normalized.getParent().equals(realWorld)) {
            throw RestoredTreeVerifier.pathEscape(candidate);
        }
        BasicFileAttributes attrs = Files.readAttributes(normalized,
            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther()
                || RestoredTreeVerifier.isWindowsReparsePoint(normalized, dosReader)
                || !normalized.toRealPath().equals(normalized)) {
            throw RestoredTreeVerifier.pathEscape(candidate);
        }
        return attrs;
    }

    private static boolean sameFileState(BasicFileAttributes first, BasicFileAttributes second) {
        if (first.size() != second.size()
                || !first.lastModifiedTime().equals(second.lastModifiedTime())) {
            return false;
        }
        Object firstKey = first.fileKey();
        Object secondKey = second.fileKey();
        return firstKey == null || secondKey == null || firstKey.equals(secondKey);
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
