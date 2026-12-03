package org.powernukkitx.polarz;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import static org.junit.jupiter.api.Assertions.*;

class PolarStoreTest {
    @TempDir Path dir;

    @Test void independentClientRoundTrip() throws Exception {
        Path file = dir.resolve("world.polar");
        byte[] key = PolarStore.chunkKey(0, -4, 7);
        byte[] data = {1, 2, 3};
        try (var world = PolarStore.createNew(file, PolarStore.Compression.STORED)) {
            var batch = new PolarStore.Batch().put(key, data).put(new byte[]{42}, new byte[0]);
            data[0] = 9;
            world.apply(batch);
            world.flushAsync().join();
            assertThrows(FileAlreadyExistsException.class, () -> PolarStore.createNew(file));
        }
        try (var world = new PolarStore(file); var chunks = world.entries(new byte[]{'P','C','H','K'})) {
            assertArrayEquals(new byte[]{1,2,3}, chunks.next().getValue());
            assertFalse(chunks.hasNext());
            world.delete(key);
            assertNull(world.get(key));
            assertArrayEquals(new byte[0], world.get(new byte[]{42}));
        }
        try (var world = new PolarStore(file)) { assertNull(world.get(key)); }
    }

    @Test void detachingWithActiveReadersKeepsEachWorldOnItsOwnFile() throws Exception {
        Path base = dir.resolve("base.polar"), match = dir.resolve("match.polar");
        byte[] key = {7};
        try (var initial = PolarStore.createNew(base)) { initial.put(key, new byte[]{1}); }
        Files.createLink(match, base);
        try (var template = new PolarStore(base); var instance = new PolarStore(match)) {
            assertArrayEquals(new byte[]{1}, template.get(key));
            assertArrayEquals(new byte[]{1}, instance.get(key));
            instance.put(key, new byte[]{2});
            instance.flush();
            assertArrayEquals(new byte[]{2}, instance.get(key));
            assertArrayEquals(new byte[]{1}, template.get(key));
        }
    }

    @Test void concurrentPointReadsRecoverAfterReaderInterruption() throws Exception {
        Path file = dir.resolve("concurrent.polar");
        byte[][] values = new byte[8][];
        try (var world = PolarStore.createNew(file)) {
            for (int i = 0; i < values.length; i++) {
                values[i] = new byte[32768 + i];
                Arrays.fill(values[i], (byte)(i + 1));
                world.put(new byte[]{(byte)i}, values[i]);
            }
            world.flush();
            assertArrayEquals(values[0], world.get(new byte[]{0}));
            try (var readers = Executors.newFixedThreadPool(4)) {
                readers.submit(() -> {
                    Thread.currentThread().interrupt();
                    try {
                        assertThrows(UncheckedIOException.class, () -> world.get(new byte[]{0}));
                    } finally {
                        Thread.interrupted();
                    }
                }).get();
                var results = new ArrayList<Future<?>>();
                for (int i = 0; i < values.length; i++) {
                    int lane = i;
                    results.add(readers.submit(() -> {
                        for (int n = 0; n < 50; n++) {
                            assertArrayEquals(values[lane], world.get(new byte[]{(byte)lane}));
                        }
                    }));
                }
                for (var result : results) result.get();
            }
        }
    }
}
