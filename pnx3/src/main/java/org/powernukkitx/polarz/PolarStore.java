package org.powernukkitx.polarz;


import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import com.google.common.io.ByteStreams;
import io.airlift.compress.zstd.ZstdInputStream;
import java.util.zip.InflaterInputStream;

public class PolarStore implements Closeable {
    public enum Compression { ZSTD, STORED }

    public static byte[] chunkKey(int dimension, int x, int z) {
        return ByteBuffer.allocate(16).putInt(IndexedPolarFile.CHUNK_KEY).putInt(dimension).putInt(x).putInt(z).array();
    }

    private static final int POLAR_MAGIC = 0x506f6c72;
    private static final int LEGACY_MAGIC = 0x504e5831;
    private static final int EXTENSION_MAGIC = 0x504e5832;
    private static final int MAX_RECORD_BYTES = 32 * 1024 * 1024;
    private static final int MAX_RECORD_KEY_BYTES = 4096;
    private static final int ATOMIC_REPLACE_ATTEMPTS = 6;


    private final Compression compression;
    private final Path file;
    private final Map<ByteBuffer, byte[]> changes = new HashMap<>();
    private IndexedPolarFile index;
    private boolean detach = true;
    private static final ExecutorService WRITERS = Executors.newFixedThreadPool(2,
            Thread.ofPlatform().daemon().name("Polar snapshot writer-", 0).factory());
    private static final System.Logger LOG = System.getLogger(PolarStore.class.getName());
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private CompletableFuture<Void> pending;
    private boolean requested;
    private boolean closing;
    private boolean dirty;
    private boolean closed;

    public PolarStore(Path file) throws IOException {
        this(file, Compression.ZSTD);
    }

    public PolarStore(Path file, Compression compression) throws IOException {
        this.compression = Objects.requireNonNull(compression);
        this.file = file.toAbsolutePath().normalize();
        index = IndexedPolarFile.open(this.file);
        if (index != null) return;
        try (var channel = FileChannel.open(file, StandardOpenOption.READ);
             var in = new DataInputStream(new BufferedInputStream(Channels.newInputStream(channel)))) {
            if (in.readInt() != POLAR_MAGIC || in.readUnsignedShort() != 7
                    || readVarInt(in) != 0 || in.readUnsignedByte() != 0) {
                throw new IOException("Unsupported PowerNukkitX Polar header");
            }
            int size = readVarInt(in);
            long fileSize = channel.size();
            if (size != fileSize - 8 - varIntSize(size) || in.readByte() != -4 || in.readByte() != 19) {
                throw new IOException("Invalid PowerNukkitX Polar payload");
            }
            int extensionSize = readVarInt(in);
            int magic = in.readInt();
            if (extensionSize < 4 || extensionSize + (long) varIntSize(extensionSize) + 3 != size || !isNativeMagic(magic)) {
                throw new IOException("Missing PowerNukkitX Polar extension");
            }
            var footer = ByteBuffer.allocate(1);
            if (channel.read(footer, fileSize - 1) != 1 || footer.get(0) != 0) {
                throw new IOException("Invalid Polar chunk count footer");
            }
            var compressed = ByteStreams.limit(in, extensionSize - 4L);
            InputStream decoded = magic == LEGACY_MAGIC ? new InflaterInputStream(compressed) : new ZstdInputStream(compressed);
            try (var extension = new DataInputStream(new BufferedInputStream(decoded))) {
                int count = extension.readInt();
                if (count < 0) throw new IOException("Invalid Polar record count");
                for (int i = 0; i < count; i++) {
                    byte[] record = readPackedRecord(extension, magic == LEGACY_MAGIC);
                    if (changes.put(recordKey(record), record) != null) {
                        throw new IOException("Duplicate Polar record");
                    }
                }
                if (extension.read() != -1) throw new IOException("Unexpected Polar extension data");
            }
        }
    }

    private static ByteBuffer recordKey(byte[] record) {
        return ByteBuffer.wrap(Arrays.copyOfRange(record, 2, PolarRecords.valueOffset(record)));
    }

    private byte[] lookup(ByteBuffer key) {
        if (changes.containsKey(key)) return changes.get(key);
        try {
            return index == null ? null : index.load(file, key);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read indexed Polar record in " + file, e);
        }
    }

    private static boolean isNativeMagic(int magic) {
        return magic == LEGACY_MAGIC || magic == EXTENSION_MAGIC;
    }

    public static boolean hasNativeHeader(Path file) {
        if (!Files.isRegularFile(file)) return false;
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            in.mark(8);
            if (in.readLong() == IndexedPolarFile.MAGIC) return true;
            in.reset();
            if (in.readInt() != POLAR_MAGIC || in.readUnsignedShort() != 7
                    || readVarInt(in) != 0 || in.readUnsignedByte() != 0) return false;
            readVarInt(in);
            in.skipNBytes(2);
            readVarInt(in);
            return isNativeMagic(in.readInt());
        } catch (IOException e) {
            return false;
        }
    }

    public static PolarStore createNew(Path path) throws IOException {
        return createNew(path, Compression.ZSTD);
    }

    public static PolarStore createNew(Path path, Compression compression) throws IOException {
        Objects.requireNonNull(compression);
        Path file = path.toAbsolutePath().normalize();
        try (var publication = IndexedPolarFile.prepare(file, null, Map.of(), false, Compression.ZSTD)) {
            Files.move(publication.replacement(), file);
        }
        return new PolarStore(file, compression);
    }

    protected static void initializeEmpty(Path path) throws IOException {
        Path file = path.toAbsolutePath().normalize();
        try (var publication = IndexedPolarFile.prepare(file, null, Map.of(), false, Compression.ZSTD)) {
            publication.install(file);
        }
    }

    public static void replaceSnapshot(Path pending, Path destination) throws IOException {
        long delayMillis = 10;
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AccessDeniedException denied) {
                if (attempt == ATOMIC_REPLACE_ATTEMPTS) throw denied;

                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    denied.addSuppressed(interrupted);
                    throw denied;
                }
                delayMillis *= 2;
            }
        }
    }

    public void ensureIndexed() throws IOException {
        lock.writeLock().lock();
        try {
            if (index != null) return;
            dirty = true;
        } finally {
            lock.writeLock().unlock();
        }
        flush();
    }

    public void flush() throws IOException {
        await(flushAsync());
    }

    public CompletableFuture<Void> flushAsync() {
        lock.writeLock().lock();
        try {
            requireOpen();
            return requestSave().copy();
        } finally {
            lock.writeLock().unlock();
        }
    }

    private CompletableFuture<Void> requestSave() {
        if (dirty) {
            requested = true;
            if (pending == null) {
                pending = new CompletableFuture<>();
                WRITERS.execute(this::drainSaves);
            }
        }
        return pending == null ? CompletableFuture.completedFuture(null) : pending;
    }

    protected void beforePublish() throws IOException { }

    private void drainSaves() {
        CompletableFuture<Void> completion;
        try {
            while (true) {
                Map<ByteBuffer, byte[]> snapshot;
                IndexedPolarFile base;
                lock.writeLock().lock();
                try {
                    if (!requested) {
                        completion = pending;
                        pending = null;
                        break;
                    }
                    snapshot = new HashMap<>(changes);
                    base = index;
                    requested = false;
                    dirty = false;
                } finally {
                    lock.writeLock().unlock();
                }
                beforePublish();
                try (var publication = IndexedPolarFile.prepare(file, base, snapshot, detach, compression)) {
                    lock.writeLock().lock();
                    try {
                        if (base != null) base.closeReader();
                        publication.install(file);
                        index = publication.index();
                        detach = false;
                        snapshot.forEach((key, value) -> changes.remove(key, value));
                    } finally {
                        lock.writeLock().unlock();
                    }
                }
            }
            completion.complete(null);
        } catch (Throwable failure) {
            lock.writeLock().lock();
            try {
                dirty = true;
                completion = pending;
                pending = null;
                requested = false;
            } finally {
                lock.writeLock().unlock();
            }
            completion.completeExceptionally(failure);
            LOG.log(System.Logger.Level.ERROR, "Failed to save Polar snapshot " + file, failure);
            if (failure instanceof Error error) throw error;
        }
    }

    protected static void await(CompletableFuture<Void> save) throws IOException {
        try {
            save.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof IOException failure) throw failure;
            throw e;
        }
    }

    private static byte[] readPackedRecord(DataInputStream in, boolean legacy) throws IOException {
        int keyLength = legacy ? in.readInt() : readVarInt(in);
        if (keyLength < 0 || keyLength > MAX_RECORD_KEY_BYTES) throw new IOException("Invalid Polar key length");
        byte[] key = null;
        if (legacy) {
            key = new byte[keyLength];
            in.readFully(key);
        }
        int valueLength = legacy ? in.readInt() : readVarInt(in);
        if (valueLength < 0 || valueLength > MAX_RECORD_BYTES) throw new IOException("Invalid Polar value length");
        if (legacy) {
            byte[] value = new byte[valueLength];
            in.readFully(value);
            return PolarRecords.pack(key, value);
        }
        int storedLength = readVarInt(in);
        if (storedLength > valueLength) throw new IOException("Invalid packed Polar value length");
        byte[] record = PolarRecords.allocate(keyLength, valueLength, storedLength);
        in.readFully(record, 2, keyLength);
        in.readFully(record, PolarRecords.payloadOffset(record), storedLength);
        if (!PolarRecords.validPayload(record)) throw new IOException("Invalid sparse Polar value");
        return record;
    }

    private static int readVarInt(DataInputStream in) throws IOException {
        int value = 0;
        for (int shift = 0; shift <= 28; shift += 7) {
            int next = in.readUnsignedByte();
            if (shift == 28 && next > 7) throw new IOException("Invalid Polar length");
            value |= (next & 127) << shift;
            if ((next & 128) == 0) return value;
        }
        throw new IOException("Invalid Polar VarInt");
    }

    private static int varIntSize(int value) {
        return Math.max(1, Math.ceilDiv(Integer.SIZE - Integer.numberOfLeadingZeros(value), 7));
    }

    private void requireOpen() {
        if (closed || closing) throw new IllegalStateException("Polar store is closed");
    }

    public byte[] get(byte[] key) {
        byte[] record;
        lock.readLock().lock();
        try {
            requireOpen();
            record = lookup(ByteBuffer.wrap(key));
        } finally {
            lock.readLock().unlock();
        }
        return record == null ? null : PolarRecords.unpack(record);
    }

    public static final class Batch {
        private final Map<ByteBuffer, byte[]> edits = new HashMap<>();

        public Batch put(byte[] key, byte[] value) {
            if (key.length > MAX_RECORD_KEY_BYTES || value.length > MAX_RECORD_BYTES) {
                throw new IllegalArgumentException("Record exceeds Polar storage limits");
            }
            edits.put(ByteBuffer.wrap(key.clone()), PolarRecords.pack(key, value));
            return this;
        }

        public Batch delete(byte[] key) {
            edits.put(ByteBuffer.wrap(key.clone()), null);
            return this;
        }
    }

    public void put(byte[] key, byte[] value) { apply(new Batch().put(key, value)); }

    public void delete(byte[] key) { apply(new Batch().delete(key)); }

    public void apply(Batch batch) { apply(batch, false); }

    protected CompletableFuture<Void> apply(Batch batch, boolean sync) {
        lock.writeLock().lock();
        try {
            requireOpen();
            applyEdits(new HashMap<>(batch.edits));
            return sync ? requestSave() : null;
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void applyEdits(Map<ByteBuffer, byte[]> staged) {
        staged.entrySet().removeIf(edit -> {
            var key = edit.getKey();
            if (edit.getValue() == null) {
                return changes.containsKey(key) ? changes.get(key) == null : index == null || !index.keys().contains(key);
            }
            return Arrays.equals(lookup(key), edit.getValue());
        });
        if (!staged.isEmpty()) {
            changes.putAll(staged);
            dirty = true;
        }
    }

    public Cursor entries() { return entries((ByteBuffer) null); }

    public Cursor entries(byte[] prefix) { return entries(ByteBuffer.wrap(prefix)); }

    private Cursor entries(ByteBuffer prefix) {
        byte[][] snapshot;
        lock.readLock().lock();
        try {
            requireOpen();
            var keys = new HashSet<ByteBuffer>();
            if (index != null) keys.addAll(index.candidates(prefix));
            keys.addAll(changes.keySet());
            var found = new ArrayList<byte[]>();
            for (var key : keys) {
                if (prefix != null && (key.remaining() < prefix.remaining()
                        || !key.slice(0, prefix.remaining()).equals(prefix))) continue;
                var record = lookup(key);
                if (record != null) found.add(record);
            }
            snapshot = found.toArray(byte[][]::new);
        } finally {
            lock.readLock().unlock();
        }
        Arrays.sort(snapshot, PolarRecords::compare);
        return new Cursor(snapshot);
    }

    @Override
    public synchronized void close() throws IOException {
        CompletableFuture<Void> save;
        lock.writeLock().lock();
        try {
            if (closed) return;
            closing = true;
            save = requestSave();
        } finally {
            lock.writeLock().unlock();
        }
        boolean success = false;
        try {
            await(save);
            success = true;
        } finally {
            lock.writeLock().lock();
            try {
                if (success) {
                    if (index != null) index.closeReader();
                    changes.clear();
                    index = null;
                    closed = true;
                }
            } finally {
                closing = false;
                lock.writeLock().unlock();
            }
        }
    }

    public static final class Cursor implements Iterator<Map.Entry<byte[], byte[]>>, AutoCloseable {
        private final byte[][] entries;
        private int cursor;

        private Cursor(byte[][] entries) { this.entries = entries; }

        public void seek(byte[] key) {
            int low = 0, high = entries.length;
            while (low < high) {
                int mid = (low + high) >>> 1;
                byte[] record = entries[mid];
                if (Arrays.compareUnsigned(record, 2, PolarRecords.valueOffset(record), key, 0, key.length) < 0) low = mid + 1;
                else high = mid;
            }
            cursor = low;
        }

        public void seekToFirst() { cursor = 0; }

        public void seekToLast() { cursor = Math.max(0, entries.length - 1); }

        public boolean hasNext() { return cursor < entries.length; }

        public boolean hasPrev() { return cursor > 0; }

        public Map.Entry<byte[], byte[]> peekNext() {
            if (!hasNext()) throw new NoSuchElementException();
            return copy(cursor);
        }

        public Map.Entry<byte[], byte[]> next() {
            var entry = peekNext();
            cursor++;
            return entry;
        }

        public Map.Entry<byte[], byte[]> peekPrev() {
            if (!hasPrev()) throw new NoSuchElementException();
            return copy(cursor - 1);
        }

        public Map.Entry<byte[], byte[]> prev() {
            var entry = peekPrev();
            cursor--;
            return entry;
        }

        private Map.Entry<byte[], byte[]> copy(int index) {
            return PolarRecords.copyEntry(entries[index]);
        }

        public void close() { }
    }
}
