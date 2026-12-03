import io.airlift.compress.zstd.ZstdInputStream;
import org.cloudburstmc.nbt.NBTInputStream;
import org.iq80.leveldb.CompressionType;
import org.iq80.leveldb.Options;
import org.iq80.leveldb.impl.Iq80DBFactory;
import org.powernukkitx.polarz.PolarStore;

import java.io.*;
import java.nio.file.*;
import java.util.*;

public class StorageBenchmark {
    record Chunk(byte[] key, byte[] value) {}

    static int varInt(DataInputStream in) throws IOException {
        int value = 0;
        for (int shift = 0; shift <= 28; shift += 7) {
            int b = in.readUnsignedByte();
            value |= (b & 127) << shift;
            if (b < 128) return value;
        }
        throw new IOException("Invalid fixture varint");
    }

    static void palette(DataInputStream in) throws IOException {
        int count = varInt(in);
        for (int i = 0; i < count; i++) in.skipNBytes(varInt(in));
        if (count > 1) in.skipNBytes(8L * varInt(in));
    }

    static List<Chunk> load(Path fixture) throws IOException {
        try (var file = new DataInputStream(Files.newInputStream(fixture))) {
            if (file.readInt() != 0x506f6c72) throw new IOException("Bad fixture magic");
            int version = file.readUnsignedShort();
            if ((version != 1 && version != 2) || file.readUnsignedByte() != 1) throw new IOException("Unexpected fixture version or compression");
            int length = varInt(file);
            byte[] bytes;
            try (var zstd = new ZstdInputStream(file)) { bytes = zstd.readAllBytes(); }
            if (bytes.length != length) throw new IOException("Wrong decompressed length");
            var stream = new ByteArrayInputStream(bytes);
            var in = new DataInputStream(stream);
            int min = in.readByte(), max = in.readByte(), count = varInt(in);
            var chunks = new ArrayList<Chunk>(count);
            var coordinates = new HashSet<Long>();
            for (int i = 0; i < count; i++) {
                int start = length - stream.available();
                int x = varInt(in), z = varInt(in);
                if (!coordinates.add((long)x << 32 | Integer.toUnsignedLong(z))) throw new IOException("Duplicate chunk");
                for (int y = min; y <= max; y++) {
                    if (in.readBoolean()) continue;
                    palette(in);
                    palette(in);
                    if (version == 1) {
                        if (in.readBoolean()) in.skipNBytes(4096);
                    } else {
                        if (in.readBoolean()) in.skipNBytes(2048);
                        if (in.readBoolean()) in.skipNBytes(2048);
                    }
                }
                int entities = varInt(in);
                for (int e = 0; e < entities; e++) {
                    in.readInt();
                    if (in.readBoolean()) in.skipNBytes(varInt(in));
                    new NBTInputStream(in, false, false, 2 * 1024 * 1024).readTag();
                }
                int maps = Integer.bitCount(in.readInt());
                for (int m = 0; m < maps; m++) in.skipNBytes(8L * varInt(in));
                chunks.add(new Chunk(PolarStore.chunkKey(0, x, z), Arrays.copyOfRange(bytes, start, length - stream.available())));
            }
            if (in.read() != -1) throw new IOException("Trailing fixture bytes");
            return chunks;
        }
    }

    static Options options(boolean create) {
        return new Options().createIfMissing(create).compressionType(CompressionType.ZLIB_RAW).blockSize(64 * 1024);
    }

    static void populate(Path dir, List<Chunk> chunks) throws IOException {
        try (var polar = PolarStore.createNew(dir.resolve("world.polar"));
             var level = new Iq80DBFactory().open(dir.resolve("db").toFile(), options(true));
             var batch = level.createWriteBatch()) {
            var polarBatch = new PolarStore.Batch();
            for (var c : chunks) {
                polarBatch.put(c.key(), c.value());
                batch.put(c.key(), c.value());
            }
            polar.apply(polarBatch);
            level.write(batch);
            level.compactRange(null, null);
        }
    }

    interface Read { byte[] get(byte[] key); }

    static long scan(Read read, List<Chunk> chunks, boolean verify) {
        long token = 0;
        for (var c : chunks) {
            byte[] got = read.get(c.key());
            if (got == null || (verify && !Arrays.equals(got, c.value()))) throw new AssertionError("Chunk mismatch");
            token += got.length + got[got.length-1];
        }
        return token;
    }

    static volatile long result;
    static double sample(Path dir, List<Chunk> chunks, boolean polar, boolean verify) throws IOException {
        long start = System.nanoTime();
        if (polar) {
            try (var db = new PolarStore(dir.resolve("world.polar"))) { result = scan(db::get, chunks, verify); }
        } else {
            try (var db = new Iq80DBFactory().open(dir.resolve("db").toFile(), options(false))) { result = scan(db::get, chunks, verify); }
        }
        return (System.nanoTime() - start) / 1e6;
    }

    static void measure(Path dir, List<Chunk> chunks, int repetitions) throws IOException {
        double polar = 0, level = 0;
        for (int i = 0; i < repetitions; i++) {
            if ((i & 1) == 0) {
                polar += sample(dir, chunks, true, false);
                level += sample(dir, chunks, false, false);
            } else {
                level += sample(dir, chunks, false, false);
                polar += sample(dir, chunks, true, false);
            }
        }
        System.out.printf(Locale.ROOT, "%s scans=%d Polarz_ms=%.3f LevelDB_ms=%.3f%n",
            dir.getFileName(), repetitions, polar / repetitions, level / repetitions);
    }

    static List<Chunk> loadNative(Path fixture) throws IOException {
        var chunks = new ArrayList<Chunk>();
        try (var db = new PolarStore(fixture);
             var entries = db.entries(new byte[]{'P', 'C', 'H', 'K'})) {
            while (entries.hasNext()) {
                var entry = entries.next();
                if (entry.getKey().length == 16) chunks.add(new Chunk(entry.getKey(), entry.getValue()));
            }
        }
        if (chunks.isEmpty()) throw new IOException("No native chunk records in " + fixture);
        return chunks;
    }

    static void benchmark(Path dir, String fixture, List<Chunk> chunks, boolean longRun) throws IOException {
        populate(dir, chunks);
        for (boolean polar : List.of(true, false)) sample(dir, chunks, polar, true);
        long dbBytes = 0;
        try (var paths = Files.walk(dir.resolve("db"))) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) dbBytes += Files.size(path);
        }
        System.out.printf("%s chunks=%d raw=%d Polarz_bytes=%d LevelDB_bytes=%d%n",fixture,chunks.size(),
            chunks.stream().mapToLong(c -> c.value().length).sum(), Files.size(dir.resolve("world.polar")), dbBytes);
        for (int i = 0; i < 3; i++) {
            sample(dir, chunks, true, false);
            sample(dir, chunks, false, false);
        }
        measure(dir, chunks, 10);
        if (longRun) measure(dir, chunks, 500);
    }

    public static void main(String[] args) throws IOException {
        if (args.length == 3 && args[0].equals("--bridge")) {
            var chunks = loadNative(Path.of(args[1]));
            benchmark(Files.createDirectory(Path.of(args[2])), "Bridge", chunks, true);
            return;
        }
        if (args.length != 2) throw new IllegalArgumentException("Expected <repo> <new-output> or --bridge <native-world.polar> <new-output>");
        Path repo = Path.of(args[0]), output = Files.createDirectory(Path.of(args[1]));
        for (String fixture : List.of("bench/bench.polar","emclobby.polar")) {
            var chunks = load(repo.resolve("src/test/resources").resolve(fixture));
            Path dir = Files.createDirectory(output.resolve(Path.of(fixture).getFileName().toString()));
            benchmark(dir, fixture, chunks, fixture.equals("emclobby.polar"));
        }
    }
}