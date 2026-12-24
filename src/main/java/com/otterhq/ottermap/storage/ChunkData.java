package com.otterhq.ottermap.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Immutable 16x16 chunk snapshot with palette-encoded blocks, heightmap, 4x4 biome grid,
 * block light levels, optional precomputed ARGB colors, and CRC32 integrity verification.
 */
public final class ChunkData {
    public static final int SIZE = 16;
    public static final int COLUMN_COUNT = SIZE * SIZE;
    public static final int BIOME_GRID_SIZE = 4;
    public static final int BIOME_COUNT = BIOME_GRID_SIZE * BIOME_GRID_SIZE;
    public static final int FORMAT_VERSION = 1;
    public static final String DEFAULT_BLOCK = "minecraft:air";
    public static final String DEFAULT_BIOME = "minecraft:plains";

    private final int chunkX;
    private final int chunkZ;
    private final long timestamp;
    private final List<String> blockPalette;
    private final short[] blockIndices;
    private final short[] heightmap;
    private final List<String> biomePalette;
    private final short[] biomeIndices;
    private final byte[] blockLight;
    private final int[] colors;

    public ChunkData(
            int chunkX,
            int chunkZ,
            long timestamp,
            List<String> blockPalette,
            short[] blockIndices,
            short[] heightmap,
            List<String> biomePalette,
            short[] biomeIndices,
            byte[] blockLight,
            int[] colors
    ) {
        if (blockPalette == null || blockPalette.isEmpty()) {
            throw new IllegalArgumentException("Block palette must not be empty");
        }
        if (biomePalette == null || biomePalette.isEmpty()) {
            throw new IllegalArgumentException("Biome palette must not be empty");
        }
        if (blockIndices == null || blockIndices.length != COLUMN_COUNT) {
            throw new IllegalArgumentException("Block indices must have length " + COLUMN_COUNT);
        }
        if (heightmap == null || heightmap.length != COLUMN_COUNT) {
            throw new IllegalArgumentException("Heightmap must have length " + COLUMN_COUNT);
        }
        if (biomeIndices == null || biomeIndices.length != BIOME_COUNT) {
            throw new IllegalArgumentException("Biome indices must have length " + BIOME_COUNT);
        }
        if (blockLight == null || blockLight.length != COLUMN_COUNT) {
            throw new IllegalArgumentException("Block light must have length " + COLUMN_COUNT);
        }
        if (colors != null && colors.length != COLUMN_COUNT) {
            throw new IllegalArgumentException("Colors must have length " + COLUMN_COUNT);
        }

        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.timestamp = timestamp;
        this.blockPalette = Collections.unmodifiableList(new ArrayList<>(blockPalette));
        this.blockIndices = blockIndices.clone();
        this.heightmap = heightmap.clone();
        this.biomePalette = Collections.unmodifiableList(new ArrayList<>(biomePalette));
        this.biomeIndices = biomeIndices.clone();
        this.blockLight = blockLight.clone();
        this.colors = colors == null ? null : colors.clone();
    }

    public int getChunkX() {
        return chunkX;
    }

    public int getChunkZ() {
        return chunkZ;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public int regionX() {
        return chunkX >> 5;
    }

    public int regionZ() {
        return chunkZ >> 5;
    }

    public int localX() {
        return chunkX & 31;
    }

    public int localZ() {
        return chunkZ & 31;
    }

    public int localIndex() {
        return (localZ() << 5) | localX();
    }

    public List<String> getBlockPalette() {
        return blockPalette;
    }

    public List<String> getBiomePalette() {
        return biomePalette;
    }

    public String getBlockId(int x, int z) {
        int idx = blockIndices[columnIndex(x, z)] & 0xFFFF;
        if (idx >= blockPalette.size()) {
            return DEFAULT_BLOCK;
        }
        return blockPalette.get(idx);
    }

    public int getHeight(int x, int z) {
        return heightmap[columnIndex(x, z)];
    }

    public String getBiomeId(int x, int z) {
        int bIdx = ((z >> 2) << 2) | (x >> 2);
        int paletteIdx = biomeIndices[bIdx] & 0xFFFF;
        if (paletteIdx >= biomePalette.size()) {
            return DEFAULT_BIOME;
        }
        return biomePalette.get(paletteIdx);
    }

    public int getBlockLight(int x, int z) {
        return blockLight[columnIndex(x, z)] & 0x0F;
    }

    public boolean hasColors() {
        return colors != null;
    }

    public int getColor(int x, int z) {
        if (colors == null) {
            return 0;
        }
        return colors[columnIndex(x, z)];
    }

    public ChunkData withTimestamp(long newTimestamp) {
        return new ChunkData(
                chunkX,
                chunkZ,
                newTimestamp,
                blockPalette,
                blockIndices,
                heightmap,
                biomePalette,
                biomeIndices,
                blockLight,
                colors
        );
    }

    /**
     * Compares terrain and visual payload ignoring capture timestamp.
     */
    public boolean contentEquals(ChunkData other) {
        if (other == null) {
            return false;
        }
        return chunkX == other.chunkX
                && chunkZ == other.chunkZ
                && blockPalette.equals(other.blockPalette)
                && Arrays.equals(blockIndices, other.blockIndices)
                && Arrays.equals(heightmap, other.heightmap)
                && biomePalette.equals(other.biomePalette)
                && Arrays.equals(biomeIndices, other.biomeIndices)
                && Arrays.equals(blockLight, other.blockLight)
                && Arrays.equals(colors, other.colors);
    }

    /**
     * Serializes the snapshot to uncompressed binary format with trailing CRC32 checksum.
     */
    public byte[] toBytes() throws IOException {
        ByteArrayOutputStream payloadOut = new ByteArrayOutputStream(2048);
        try (DataOutputStream out = new DataOutputStream(payloadOut)) {
            out.writeByte(FORMAT_VERSION);
            out.writeInt(chunkX);
            out.writeInt(chunkZ);
            out.writeLong(timestamp);

            out.writeShort(blockPalette.size());
            for (String blockId : blockPalette) {
                writeString(out, blockId);
            }
            for (short index : blockIndices) {
                out.writeShort(index);
            }

            for (short height : heightmap) {
                out.writeShort(height);
            }

            out.writeShort(biomePalette.size());
            for (String biomeId : biomePalette) {
                writeString(out, biomeId);
            }
            for (short index : biomeIndices) {
                out.writeShort(index);
            }

            out.write(blockLight);

            if (colors != null) {
                out.writeBoolean(true);
                for (int color : colors) {
                    out.writeInt(color);
                }
            } else {
                out.writeBoolean(false);
            }
        }

        byte[] payload = payloadOut.toByteArray();
        CRC32 crc = new CRC32();
        crc.update(payload);
        int checksum = (int) crc.getValue();

        byte[] result = Arrays.copyOf(payload, payload.length + 4);
        result[payload.length] = (byte) ((checksum >>> 24) & 0xFF);
        result[payload.length + 1] = (byte) ((checksum >>> 16) & 0xFF);
        result[payload.length + 2] = (byte) ((checksum >>> 8) & 0xFF);
        result[payload.length + 3] = (byte) (checksum & 0xFF);
        return result;
    }

    /**
     * Deserializes a chunk snapshot and validates its CRC32 checksum.
     */
    public static ChunkData fromBytes(byte[] raw) throws IOException {
        if (raw == null || raw.length < 5) {
            throw new IOException("Chunk payload too short");
        }

        int payloadLen = raw.length - 4;
        int storedChecksum = ((raw[payloadLen] & 0xFF) << 24)
                | ((raw[payloadLen + 1] & 0xFF) << 16)
                | ((raw[payloadLen + 2] & 0xFF) << 8)
                | (raw[payloadLen + 3] & 0xFF);

        CRC32 crc = new CRC32();
        crc.update(raw, 0, payloadLen);
        int computedChecksum = (int) crc.getValue();
        if (storedChecksum != computedChecksum) {
            throw new IOException("Chunk CRC32 mismatch: expected "
                    + Integer.toHexString(storedChecksum) + ", got " + Integer.toHexString(computedChecksum));
        }

        try (ByteArrayInputStream bais = new ByteArrayInputStream(raw, 0, payloadLen);
             DataInputStream in = new DataInputStream(bais)) {
            int version = in.readUnsignedByte();
            if (version != FORMAT_VERSION) {
                throw new IOException("Unsupported chunk format version: " + version);
            }

            int chunkX = in.readInt();
            int chunkZ = in.readInt();
            long timestamp = in.readLong();

            int blockPaletteSize = in.readUnsignedShort();
            if (blockPaletteSize == 0 || blockPaletteSize > 4096) {
                throw new IOException("Invalid block palette size: " + blockPaletteSize);
            }
            List<String> blockPalette = new ArrayList<>(blockPaletteSize);
            for (int i = 0; i < blockPaletteSize; i++) {
                blockPalette.add(readString(in));
            }
            short[] blockIndices = new short[COLUMN_COUNT];
            for (int i = 0; i < COLUMN_COUNT; i++) {
                short idx = in.readShort();
                if ((idx & 0xFFFF) >= blockPaletteSize) {
                    throw new IOException("Block palette index out of bounds: " + idx);
                }
                blockIndices[i] = idx;
            }

            short[] heightmap = new short[COLUMN_COUNT];
            for (int i = 0; i < COLUMN_COUNT; i++) {
                heightmap[i] = in.readShort();
            }

            int biomePaletteSize = in.readUnsignedShort();
            if (biomePaletteSize == 0 || biomePaletteSize > 1024) {
                throw new IOException("Invalid biome palette size: " + biomePaletteSize);
            }
            List<String> biomePalette = new ArrayList<>(biomePaletteSize);
            for (int i = 0; i < biomePaletteSize; i++) {
                biomePalette.add(readString(in));
            }
            short[] biomeIndices = new short[BIOME_COUNT];
            for (int i = 0; i < BIOME_COUNT; i++) {
                short idx = in.readShort();
                if ((idx & 0xFFFF) >= biomePaletteSize) {
                    throw new IOException("Biome palette index out of bounds: " + idx);
                }
                biomeIndices[i] = idx;
            }

            byte[] blockLight = new byte[COLUMN_COUNT];
            in.readFully(blockLight);
            for (int i = 0; i < COLUMN_COUNT; i++) {
                blockLight[i] = (byte) (blockLight[i] & 0x0F);
            }

            boolean hasColors = in.readBoolean();
            int[] colors = null;
            if (hasColors) {
                colors = new int[COLUMN_COUNT];
                for (int i = 0; i < COLUMN_COUNT; i++) {
                    colors[i] = in.readInt();
                }
            }

            if (bais.available() != 0) {
                throw new IOException("Unexpected trailing bytes in chunk payload: " + bais.available());
            }

            return new ChunkData(
                    chunkX, chunkZ, timestamp,
                    blockPalette, blockIndices, heightmap,
                    biomePalette, biomeIndices, blockLight, colors
            );
        }
    }

    public byte[] toCompressedBytes() throws IOException {
        return Lz4Codec.compressWithLength(toBytes());
    }

    public static ChunkData fromCompressedBytes(byte[] compressed) throws IOException {
        try {
            byte[] raw = Lz4Codec.decompressWithLength(compressed);
            return fromBytes(raw);
        } catch (IllegalArgumentException ex) {
            throw new IOException("Failed to decompress chunk data", ex);
        }
    }

    public static int columnIndex(int x, int z) {
        if (x < 0 || x >= SIZE || z < 0 || z >= SIZE) {
            throw new IndexOutOfBoundsException("Column out of bounds: (" + x + ", " + z + ")");
        }
        return (z << 4) | x;
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 1024) {
            throw new IOException("Identifier string too long: " + bytes.length);
        }
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readUnsignedShort();
        if (len > 1024) {
            throw new IOException("Identifier string too long: " + len);
        }
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    public static Builder builder(int chunkX, int chunkZ) {
        return new Builder(chunkX, chunkZ);
    }

    /**
     * Builder that automatically deduplicates block and biome palettes.
     */
    public static final class Builder {
        private final int chunkX;
        private final int chunkZ;
        private long timestamp = System.currentTimeMillis();
        private final List<String> blockPalette = new ArrayList<>();
        private final Map<String, Short> blockLookup = new HashMap<>();
        private final short[] blockIndices = new short[COLUMN_COUNT];
        private final short[] heightmap = new short[COLUMN_COUNT];
        private final List<String> biomePalette = new ArrayList<>();
        private final Map<String, Short> biomeLookup = new HashMap<>();
        private final short[] biomeIndices = new short[BIOME_COUNT];
        private final byte[] blockLight = new byte[COLUMN_COUNT];
        private int[] colors;

        private Builder(int chunkX, int chunkZ) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            short airIdx = registerBlock(DEFAULT_BLOCK);
            Arrays.fill(blockIndices, airIdx);
            short plainsIdx = registerBiome(DEFAULT_BIOME);
            Arrays.fill(biomeIndices, plainsIdx);
        }

        public Builder timestamp(long timestamp) {
            this.timestamp = timestamp;
            return this;
        }

        public Builder setColumn(int x, int z, String blockId, int height, int light) {
            int idx = columnIndex(x, z);
            blockIndices[idx] = registerBlock(blockId == null ? DEFAULT_BLOCK : blockId);
            heightmap[idx] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, height));
            blockLight[idx] = (byte) Math.max(0, Math.min(15, light));
            return this;
        }

        public Builder setColumn(int x, int z, String blockId, int height, int light, int argbColor) {
            setColumn(x, z, blockId, height, light);
            if (argbColor != 0) {
                if (colors == null) {
                    colors = new int[COLUMN_COUNT];
                }
                colors[columnIndex(x, z)] = argbColor;
            }
            return this;
        }

        public Builder setBiome(int bx, int bz, String biomeId) {
            if (bx < 0 || bx >= BIOME_GRID_SIZE || bz < 0 || bz >= BIOME_GRID_SIZE) {
                throw new IndexOutOfBoundsException("Biome cell out of bounds: (" + bx + ", " + bz + ")");
            }
            biomeIndices[(bz << 2) | bx] = registerBiome(biomeId == null ? DEFAULT_BIOME : biomeId);
            return this;
        }

        public Builder fillBiome(String biomeId) {
            short idx = registerBiome(biomeId == null ? DEFAULT_BIOME : biomeId);
            Arrays.fill(biomeIndices, idx);
            return this;
        }

        public ChunkData build() {
            return new ChunkData(
                    chunkX, chunkZ, timestamp,
                    blockPalette, blockIndices, heightmap,
                    biomePalette, biomeIndices, blockLight, colors
            );
        }

        private short registerBlock(String id) {
            return blockLookup.computeIfAbsent(id, key -> {
                short next = (short) blockPalette.size();
                blockPalette.add(key);
                return next;
            });
        }

        private short registerBiome(String id) {
            return biomeLookup.computeIfAbsent(id, key -> {
                short next = (short) biomePalette.size();
                biomePalette.add(key);
                return next;
            });
        }
    }
}
