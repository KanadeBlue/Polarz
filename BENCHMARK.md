# Polarz and LevelDB benchmark

This storage benchmark supports the two bundled Java Polar fixtures and a separately supplied native Bridge world. It compares the Java 21 Polarz PNX3 library with PowerNukkitX's HiveMC LevelDB backend. The [README](README.md#polarz-and-leveldb-benchmark) reports the mean time and disk footprint.

## Workload

For the bundled Java fixtures, the harness decompresses each input once, finds the original byte boundaries of every serialized chunk and keeps its signed chunk coordinates. It writes exactly one identical key and value per coordinate to each database. The key is the native 16-byte PCHK key for dimension zero. The value contains the fixture's original Java-format chunk record. These benchmark files are for storage comparisons. Playable Bedrock worlds require the server's chunk importer and serializer.

| Fixture | Distinct chunks | Total value bytes |
| --- | ---: | ---: |
| `src/test/resources/bench/bench.polar` | 1,024 | 24,789,733 |
| `src/test/resources/emclobby.polar` | 5,985 | 12,199,343 |
| Bridge (native import) | 17 | 1,275,806 |

The Bridge run used a fresh PowerNukkitX sparse import of the Java upload with SHA-256 `55edf199de7060043ebdfd36a047e25646270aae09f8ab40847b86e818629bf1`. Of 602 source chunks, 585 were implicit void. The harness reads the 17 native PCHK key/value pairs, in sorted key order, into both stores. Map metadata and runtime edits are excluded. The size figures describe these chunk-only benchmark stores. The Bridge series used a separate JVM with the same heap, warmup, alternating order and validation as the bundled fixtures. It measures open/read/close time. The live Bridge round reset clears placed blocks in memory and was not timed here.

Polarz uses its default ZSTD writer and sparse packing. LevelDB uses HiveMC 1.1.0, ZLIB_RAW compression and 64 KiB blocks as configured in PowerNukkitX. Setup includes an explicit LevelDB compaction. After closing and reopening each store, the harness verifies every returned value byte-for-byte against the input. It then records the logical size of the PNX3 file and the sum of all regular files in the LevelDB directory, including its manifest and log.

Each timed scan opens a fresh store, looks up every distinct chunk once in fixture order, consumes the returned array length and final byte, and closes the store. Three untimed scans per backend warm up each fixture. The backend that runs first alternates between measured iterations. The 500-scan lobby series follows its 10-scan series in the same JVM. The OS file cache stays warm. Parsing the Java upload, building game-engine chunk objects, writes, map generation and server ticks are outside the timing. The historical Minestom benchmark repeatedly requested (0, 0) inside its coordinate loops, so its timings describe a different workload.

## Reproduce on Windows

Use Java 21 and the sibling PowerNukkitX-Polarz server JAR built with the standalone PNX3 library. The server JAR supplies the tested storage backends, Zstandard decoder and NBT reader. The harness runs as a Java program without starting a server. From the Polarz repository root, run the following in PowerShell.

```powershell
$jar = (Resolve-Path ../PowerNukkitX-Polarz/build/powernukkitx.jar).Path
$run = New-Item -ItemType Directory ("build/bench-" + [guid]::NewGuid()) -Force
javac --release 21 -proc:none -cp $jar -d $run pnx3/benchmark/StorageBenchmark.java
java -Xms512m -Xmx1g -cp "$run;$jar" StorageBenchmark . "$run/stores"
```

To benchmark Bridge on its own, supply the imported native world file after compiling the harness above. The original map is not bundled.

```powershell
$bridge = (Resolve-Path 'path/to/imported/world.polar').Path
java -Xms512m -Xmx1g -cp "$run;$jar" StorageBenchmark --bridge "$bridge" "$run/bridge-stores"
```

The output directory for the stores must be new. The harness prints elapsed milliseconds per scan and sizes in bytes, and retains the generated databases for inspection. The reported run used Temurin 21.0.13.1 on Windows build 26300 with an AMD Ryzen 5 5500F. Results are from one JVM on one host. Repeated point lookups, cold-cache reads and concurrent match traffic can give different results.
## Reader optimization

The current run uses the same fixtures, scan order, heap, warmup and verification as the previous run. Each open reader reuses a file channel for positional reads, and each reading thread reuses its Zstandard decoder for frames up to 128 KiB. Chunks are still loaded on demand with frame CRC32C and packed-record validation. The old region mean was 455.752 ms for 10 scans. The old 500-scan means were 1,912.288 ms for the lobby and 7.906 ms for Bridge.

The writer and PNX3 layout are unchanged. PNX3 uses 38 index bytes per native chunk, including its 16-byte key. For the 5,985-chunk lobby, the active index and header alone need at least 227,498 bytes. A file 30% smaller than the measured 281,987-byte LevelDB store would need to fit in 197,390 bytes. Reaching that disk target on this fixture requires a more compact index representation.
