# Polarz

Polarz is a Java 21 library for the native PowerNukkitX indexed Polar format (PNX3). It reads and writes binary records, including native chunk payloads and world metadata. It supports lazy point reads, atomic edit batches, asynchronous incremental saves, copy-on-write file detachment, and the earlier native PNX1/PNX2 formats. Bedrock chunk objects and the Hollow Cube Java map importer live in the server adapter.

From the Polarz repository root, run `gradlew.bat -p pnx3 build` to test and package the library. Run `gradlew.bat -p pnx3 publishToMavenLocal` for local Maven or Gradle consumption. Other projects can also include this directory as a Gradle composite build.

```kotlin
repositories {
    mavenLocal()
    mavenCentral()
}
dependencies {
    implementation("org.powernukkitx:polarz:0.1.0-SNAPSHOT")
}
```

```java
import java.nio.file.Path;
import org.powernukkitx.polarz.PolarStore;

Path path = Path.of("world.polar");
byte[] key = PolarStore.chunkKey(0, -4, 7);
try (var world = PolarStore.createNew(path)) {
    world.put(key, serializedChunk);
}
try (var world = new PolarStore(path)) {
    byte[] bytes = world.get(key);
}
```

Supply a valid serialized chunk for a file intended for the game server. A missing record returns null. Use `PolarStore.Batch` with `apply` for atomic multi-key edits. Keep each batch on one thread. `entries(prefix)` captures matching values as a sorted snapshot. `flushAsync()` reports durable completion and `close()` flushes pending edits. Use one writable store per file. Creating a new store requires an unused filename. Opening an existing file defaults to ZSTD for subsequent writes. Pass `PolarStore.Compression.STORED` to use raw Zstandard blocks. [PNX3 file format](FORMAT.md)
