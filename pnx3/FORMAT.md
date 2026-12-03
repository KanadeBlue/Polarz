# PowerNukkitX indexed Polar world format (PNX3)

PNX3 stores a world as one seekable file, conventionally `world.polar`. It is a PowerNukkitX-specific container. Hollow Cube Java Polar uploads use a different header and are imported by the server. An older native PNX1/PNX2 snapshot is upgraded on load. Keep an original snapshot when an older tool needs to read it.

## Opening a world

All container integers are big-endian. Offsets are absolute byte positions. CRC fields contain the low 32 bits of CRC32C (Castagnoli), stored big-endian. Check lengths against the file and the limits below before allocating buffers.

| Offset | Bytes | Field |
| --- | ---: | --- |
| 0 | 8 | ASCII `PolrPNX3`, hex `50 6f 6c 72 50 4e 58 33` |
| 8 | 28 | Commit slot A |
| 36 | 28 | Commit slot B |

Each slot holds, in order, a signed 64-bit generation, signed 64-bit index offset, signed 32-bit index length, index CRC32C and slot CRC32C. Compute the slot CRC over its first 24 bytes. Ignore slots with invalid CRC or nonpositive generation. Select the valid slot with the highest generation. Reject a missing commit, an out-of-bounds index or an index checksum mismatch. A valid commit can end before the physical end of the file.

## Index and lazy lookup

The index starts with a nonnegative signed 32-bit entry count, followed by that many entries in unspecified order. Each key must be unique. The maximum index size is 256 MiB.

| Entry field | Encoding |
| --- | --- |
| Key | Unsigned 16-bit length (maximum 4096), then that many bytes |
| Frame offset | Signed 64-bit, at least 64 |
| Frame length | Positive signed 32-bit |
| Packed record length | Positive signed 32-bit, including key and record header |
| Frame checksum | CRC32C of the exact frame bytes |

Every frame must end at or before the selected index. No trailing index bytes are permitted. The maximum packed length is 32 MiB + 4102 bytes. The reader allows a frame length up to that limit plus 1 MiB.

A native chunk key is exactly 16 bytes. The first four are ASCII `PCHK`, followed by signed 32-bit dimension ID, chunk X and chunk Z. For example, dimension 0 and chunk (-1, 2) has key `5043484b 00000000 ffffffff 00000002`. Cache the index on open. For a point lookup, seek to the matching frame, verify its checksum and decompress just that frame. A missing key means there is no stored record. World generation controls what appears there. A full database iterator deliberately reads all values.

A minimal point lookup follows this sequence.

```text
commit = highestPositiveGenerationWithValidSlotCRC(header.slots)
index  = readExactly(commit.indexOffset, commit.indexLength)
verifyCRC32C(index, commit.indexCRC)
entry  = parseIndex(index).get("PCHK" + bigEndianI32(dimension, chunkX, chunkZ))
if entry is absent: return absent
frame  = readExactly(entry.offset, entry.frameLength)
verifyCRC32C(frame, entry.frameCRC)
packed = decodeZstandard(frame, expectedLength=entry.packedLength)
return validateKeyAndUnpack(packed, entry.key)
```

World configuration uses the UTF-8 key `PNX_POLAR_CONFIG` and a UTF-8 JSON value. Each dimension's level metadata uses `PNX_POLAR_METADATA_` followed by its decimal dimension ID. The current writer prefixes that value with `0a 00 00 00 44 0b 00 00`, then writes a Bedrock little-endian NBT compound.

## Record frame and sparse payload

Each frame is independently decodable with a standard Zstandard decoder. Its output must have the indexed packed length. Parse an unsigned 16-bit key length, the repeated key, and a signed 32-bit raw value length (0 through 32 MiB). Verify the key against the index. The remaining bytes encode the value.

- If the remaining length equals the raw length, copy it as-is.
- Otherwise the encoding must be shorter. Split the raw output into consecutive 32-byte blocks, with a possibly shorter last block. Read one bitmap bit per block, starting at bit 0 of byte 0. Unused bits in the last bitmap byte must be zero. For each set bit, consume the corresponding block's exact bytes. Fill other blocks with zeros. Reject truncated or outstanding bytes.

For example, an uncompressed packed record holding key `41` and 32 zero bytes is `00 01 41 00 00 00 20 00`. Its last byte is the empty block bitmap.

## Chunk values, version 1

After unpacking a `PCHK` value, read the fields below in order. The outer counts, height values and section bounds are big-endian. Embedded NBT compounds use the Bedrock little-endian NBT encoding.

1. Version byte `1`, block-entity count (i32) and compounds, then entity count (i32) and compounds.
2. Chunk state byte (0 new, 1 started, 2 generated, 3 populated, 4 finished), then 256 signed 16-bit heights relative to the dimension minimum height, indexed by (z × 16 + x).
3. Minimum section Y and section count (both i32). They must match the world dimension.
4. For each section from bottom to top, read an unsigned layer-count byte. Zero denotes an absent section. Otherwise read a persistent Bedrock block-state palette per layer, a runtime biome palette, a block-light array and a sky-light array. Palette headers describe the bits per entry. Storage words and palette counts/IDs are little-endian. A light array starts with mode 0 and one byte repeated 2048 times, or mode 1 and 2048 literal bytes.
5. A final little-endian NBT compound contains extra data, including serialized scheduled ticks. Reject trailing bytes.

The exact palette encodings and chunk field order are implemented in the server adapter classes `Palette.java` and `PolarChunkSerializer.java`. Preserve unknown record keys and values when rewriting a world.

## Saving and compression settings

Append frames for changed values and write a complete new index that reuses the old offsets for unchanged values. Omit deleted keys from the index. Flush frames and index before writing and flushing the next commit slot. Generation 1 uses A, generation 2 uses B, then alternate. Readers ignore an uncommitted tail. Compaction may move all live frames to a replacement file. For an independent backup, stop the writer or take a consistent filesystem snapshot.

Set the write mode in `pnx.yml` and restart the server.

```yaml
chunk-settings:
  polarCompression: ZSTD
```

| Mode | New and modified records |
| --- | --- |
| `ZSTD` (default) | Compress the packed record into a Zstandard frame. |
| `STORED` | Write the packed bytes as raw blocks inside a Zstandard frame. Sparse packing and checksums still apply. |

Both modes use the same PNX3 magic and decoder. A single file can contain both. Switching modes leaves existing frames in their original encoding until their values change. The stored writer uses a 128 KiB window, four-byte content size and raw blocks up to 128 KiB. [Zstandard frame specification](https://www.rfc-editor.org/rfc/rfc8878.html)
