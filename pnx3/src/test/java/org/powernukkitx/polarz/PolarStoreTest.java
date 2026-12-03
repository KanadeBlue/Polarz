package org.powernukkitx.polarz;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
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
}
