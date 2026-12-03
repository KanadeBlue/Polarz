# Polar

Native PowerNukkitX worlds use the [Polarz PNX3 library](pnx3/README.md), a standalone Java 21 storage engine. See its [binary format](pnx3/FORMAT.md) and [LGPL license](pnx3/LICENSE).

[![license](https://img.shields.io/github/license/Minestom/MinestomDataGenerator.svg)](LICENSE)

A world format for Minestom designed for simpler and smaller handling of small worlds, particularly for user generated
content where size matters.

Polar generally should not be used for large worlds, since it stores worlds in a single file and does not
allow random access of chunks (the entire world must be loaded to read chunks). As a general rule of thumb,
Polar should only be used for worlds small enough that they are OK being completely kept in memory.

The Polar format is described in [FORMAT.md](FORMAT.md).

## Features

* Fast to load
* Small file size
* Simple to use
* [Anvil conversion](#anvil-interop)

## Install

Polar is available on [maven central](https://search.maven.org/search?q=g:dev.hollowcube%20AND%20a:polar).

```groovy
repositories {
    mavenCentral()
}

dependencies {
    implementation 'dev.hollowcube:polar:<see releases>'
}
```

## Usage

Polar provides a `ChunkLoader` implementation for use with Minestom `Instance`s.

```
// Loading
Instance instance=...;
instance.setChunkLoader(new PolarLoader(Path.of("/path/to/file.polar")));

// Saving
instance.saveChunksToStorage();
```

### Anvil interop

Anvil conversion utilities are also included, and can be used something like the following.

> Note: Anvil conversion is only guaranteed to work on the latest version worlds. Try loading and saving the world in a
> vanilla client or server if it doesnt work!

```
var polarWorld = AnvilPolar.anvilToPolar(Path.of("/path/to/anvil/world/dir"));
var polarWorldBytes=PolarWriter.write(polarWorld);
```

### ChunkSelector

Most Polar functions take a `ChunkSelector` as an optional parameter to select which chunks to include in that
operation.
For example, to convert an anvil world while only selecting a 5 chunk radius around 0,0, you could do the following:

```
AnvilPolar.anvilToPolar(Path.of("/path/to/anvil/world/dir"), ChunkSelector.radius(5));
```

### User data & callbacks

By default, Polar only stores blocks, biomes, block entities, and light data. However, in many cases it is desirable
to have some additional user specific data stored in the world. To accommodate this use case, Polar chunks each have
a "user data" field, which can contain any arbitrary data. To work with it, you must implement `PolarWorldAccess`,
and provide an instance to the `PolarLoader` for example, the following will write the time of save in each chunks
user data:

```java
public class UpdateTimeWorldAccess implements PolarWorldAccess {
    private static final Logger logger = LoggerFactory.getLogger(UpdateTimeWorldAccess.class);

    @Override
    public void loadChunkData(@NotNull Chunk chunk, @Nullable NetworkBuffer userData) {
        if (userData == null) return; // No saved data, probably first load

        long lastSaveTime = userData.read(NetworkBuffer.LONG);
        logger.info("loading chunk {}, {} which was saved at {}.", chunk.getChunkX(), chunk.getChunkZ(), lastSaveTime);
    }

    @Override
    public void saveChunkData(@NotNull Chunk chunk, @NotNull NetworkBuffer userData) {
        userData.write(NetworkBuffer.LONG, System.currentTimeMillis());
    }
}
```

Using a `PolarWorldAccess` implementation is as simple as attaching it to the `PolarLoader`:
`new PolarLoader(world).setWorldAccess(new UpdateTimeWorldAccess())`

## Polarz and LevelDB benchmark

Mean milliseconds to open a store, read every distinct chunk once, and close it. Both backends stored identical serialized chunk records. Lower values indicate faster full-map reads.

| Fixture | Scans | Polarz (ZSTD), ms/scan | LevelDB (ZLIB_RAW), ms/scan | Lower time with Polarz |
| --- | ---: | ---: | ---: | ---: |
| 1.19.4 Region | 10 | 77.109 | 250.166 | 69.2% |
| EmortalMC Lobby | 10 | 38.913 | 568.360 | 93.2% |
| EmortalMC Lobby | 500 | 38.588 | 562.074 | 93.1% |
| Bridge (native import) | 10 | 4.606 | 32.417 | 85.8% |
| Bridge (native import) | 500 | 2.052 | 23.644 | 91.3% |

Logical disk footprint after setup, validation and LevelDB compaction.

| Fixture | Distinct chunks | Polarz, bytes | LevelDB, bytes |
| --- | ---: | ---: | ---: |
| 1.19.4 Region | 1,024 | 6,120,633 | 5,311,564 |
| EmortalMC Lobby | 5,985 | 994,977 | 281,987 |
| Bridge (native import) | 17 | 28,453 | 28,742 |

Polarz had the lower mean scan time on all three fixtures. Disk sizes stayed the same as before the reader changes. LevelDB used less disk on the region and lobby, and Polarz used 289 fewer bytes on Bridge. The Bridge figures cover native terrain records only, with 585 implicit void chunks omitted. Timing covers record reads through the storage API. Game-engine chunk construction and terrain generation are outside the measurement. [Methodology and reproduction steps](BENCHMARK.md)

## Contributing

Contributions via PRs and issues are always welcome.

## License

The Minestom Polar sources are licensed under the [MIT License](LICENSE). The native PNX3 storage library carries its [own LGPL license](pnx3/LICENSE).
