package org.tavall.abstractcache.semantic.storage.disk;

import org.tavall.abstractcache.semantic.model.CacheTier;
import org.tavall.abstractcache.semantic.model.SemanticCacheKey;
import org.tavall.abstractcache.semantic.spi.CacheTierAdapter;
import org.tavall.abstractcache.semantic.spi.StorageKeyUtil;
import org.tavall.abstractcache.semantic.spi.StoredCacheRecord;
import org.tavall.abstractcache.semantic.spi.StoredCacheRecordSerializer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import java.nio.file.Files;

/**
 * Local disk-backed adapter for the semantic cache engine.
 */
public final class LocalDiskTierAdapter implements CacheTierAdapter {

    private final Path baseDirectory;

    public LocalDiskTierAdapter(Path baseDirectory) {
        this.baseDirectory = baseDirectory;
    }

    @Override
    public CacheTier tier() {
        return CacheTier.LOCAL_DISK;
    }

    @Override
    public boolean isAvailable() {
        try {
            Files.createDirectories(baseDirectory);
            return true;
        } catch (IOException exception) {
            return false;
        }
    }

    @Override
    public Optional<StoredCacheRecord> get(SemanticCacheKey key) {
        Path file = resolvePath(key);
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(readRecord(file));
        } catch (UnreadableRecordException exception) {
            remove(key);
            return Optional.empty();
        } catch (IOException exception) {
            // The disk failed, not the record: it may be readable next time.
            return Optional.empty();
        }
    }

    @Override
    public void put(StoredCacheRecord record) {
        try {
            Path file = resolvePath(record.key());
            Files.createDirectories(file.getParent());
            // Its own name per write: two threads may store the same key at once.
            Path tempFile = Files.createTempFile(file.getParent(), "write", ".tmp");
            try {
                // On the disk, not only in the system's memory, before the caller may drop its copy.
                try (FileChannel channel = FileChannel.open(tempFile, StandardOpenOption.WRITE)) {
                    ByteBuffer bytes = ByteBuffer.wrap(StoredCacheRecordSerializer.serialize(record));
                    while (bytes.hasRemaining()) {
                        channel.write(bytes);
                    }
                    channel.force(true);
                }
                Files.move(tempFile, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tempFile);
            }
        } catch (IOException exception) {
            throw new IllegalStateException("failed to write local disk cache record", exception);
        }
    }

    @Override
    public void remove(SemanticCacheKey key) {
        try {
            Files.deleteIfExists(resolvePath(key));
        } catch (IOException exception) {
            throw new IllegalStateException("failed to remove local disk cache record", exception);
        }
    }

    @Override
    public List<StoredCacheRecord> scanExpired(Instant now, int limit) {
        List<StoredCacheRecord> expired = new ArrayList<>();
        for (StoredCacheRecord record : snapshotRecords()) {
            if (record.isExpired(now)) {
                expired.add(record);
                if (expired.size() >= limit) {
                    break;
                }
            }
        }
        return expired;
    }

    @Override
    public List<StoredCacheRecord> snapshotRecords() {
        if (!Files.exists(baseDirectory)) {
            return List.of();
        }
        List<StoredCacheRecord> records = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(baseDirectory)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".cache"))
                    .sorted()
                    .toList();
            for (Path file : files) {
                try {
                    records.add(readRecord(file));
                } catch (UnreadableRecordException exception) {
                    Files.deleteIfExists(file);
                } catch (IOException exception) {
                    // Removed in the meantime, or the disk failed for a moment. The record stays as it is.
                }
            }
        } catch (IOException exception) {
            throw new IllegalStateException("failed to snapshot local disk cache records", exception);
        }
        return records;
    }

    private Path resolvePath(SemanticCacheKey key) {
        String domainSegment = key.domain() == null ? "UNKNOWN" : key.domain().name();
        return baseDirectory
                .resolve(tier().name())
                .resolve(domainSegment)
                .resolve(StorageKeyUtil.storageKey(key) + ".cache");
    }

    private StoredCacheRecord readRecord(Path file) throws IOException {
        try {
            return StoredCacheRecordSerializer.deserialize(Files.readAllBytes(file));
        } catch (RuntimeException exception) {
            throw new UnreadableRecordException(exception);
        }
    }

    /** The bytes were read but are no cache record. */
    private static final class UnreadableRecordException extends IOException {

        private UnreadableRecordException(RuntimeException cause) {
            super("failed to deserialize cache record", cause);
        }
    }
}
