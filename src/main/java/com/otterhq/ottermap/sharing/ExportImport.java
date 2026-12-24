package com.otterhq.ottermap.sharing;

import com.otterhq.ottermap.storage.ChunkData;
import com.otterhq.ottermap.storage.MapStorage;
import com.otterhq.ottermap.storage.MergeEngine;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Out-of-band export and import for {@code .ottermap-export} files supporting full dimensions
 * and partial region bounding boxes.
 *
 * <p>Format: magic "OMEX", int version (1), UTF dimension, long exportedAt, int chunkCount,
 * followed by {@code chunkCount} LZ4-compressed {@link ChunkData} blobs prefixed by byte length.
 */
public final class ExportImport {
    public static final byte[] MAGIC = {'O', 'M', 'E', 'X'};
    public static final int FORMAT_VERSION = 1;
    public static final String EXTENSION = ".ottermap-export";

    private ExportImport() {
    }

    /**
     * Exports every chunk in the given dimension to an {@code .ottermap-export} archive.
     */
    public static int exportDimension(MapStorage storage, String serverId, String dimension, Path outputFile)
            throws IOException {
        String normDim = MapStorage.normalizeDimensionId(dimension);
        List<int[]> regions = storage.listRegionCoords(serverId, normDim);
        List<ChunkData> allChunks = new ArrayList<>();
        for (int[] coords : regions) {
            allChunks.addAll(storage.getRegionChunks(serverId, normDim, coords[0], coords[1]));
        }
        return writeArchive(normDim, allChunks, outputFile);
    }

    /**
     * Exports chunks within an inclusive region coordinate bounding box.
     */
    public static int exportRegions(
            MapStorage storage,
            String serverId,
            String dimension,
            int minRegionX,
            int minRegionZ,
            int maxRegionX,
            int maxRegionZ,
            Path outputFile
    ) throws IOException {
        String normDim = MapStorage.normalizeDimensionId(dimension);
        int loX = Math.min(minRegionX, maxRegionX);
        int hiX = Math.max(minRegionX, maxRegionX);
        int loZ = Math.min(minRegionZ, maxRegionZ);
        int hiZ = Math.max(minRegionZ, maxRegionZ);

        List<ChunkData> selected = new ArrayList<>();
        for (int rz = loZ; rz <= hiZ; rz++) {
            for (int rx = loX; rx <= hiX; rx++) {
                selected.addAll(storage.getRegionChunks(serverId, normDim, rx, rz));
            }
        }
        return writeArchive(normDim, selected, outputFile);
    }

    /**
     * Reads the stored dimension identifier from an export archive header.
     */
    public static String readExportDimension(Path inputFile) throws IOException {
        try (DataInputStream in = new DataInputStream(Files.newInputStream(inputFile))) {
            validateHeader(in);
            return readString(in);
        }
    }

    /**
     * Imports an {@code .ottermap-export} file into storage using newest-timestamp-wins merging.
     */
    public static MergeEngine.MergeResult importFile(
            MapStorage storage,
            String serverId,
            String overrideDimension,
            Path inputFile
    ) throws IOException {
        List<ChunkData> chunks = new ArrayList<>();
        String targetDim;
        try (DataInputStream in = new DataInputStream(Files.newInputStream(inputFile))) {
            validateHeader(in);
            String fileDim = readString(in);
            in.readLong(); // exportedAt timestamp
            targetDim = (overrideDimension == null || overrideDimension.isBlank())
                    ? fileDim
                    : MapStorage.normalizeDimensionId(overrideDimension);

            int chunkCount = in.readInt();
            if (chunkCount < 0) {
                throw new IOException("Invalid export chunk count: " + chunkCount);
            }
            for (int i = 0; i < chunkCount; i++) {
                int len = in.readInt();
                if (len <= 0 || len > 16 * 1024 * 1024) {
                    throw new IOException("Invalid exported chunk blob size: " + len);
                }
                byte[] compressed = new byte[len];
                in.readFully(compressed);
                chunks.add(ChunkData.fromCompressedBytes(compressed));
            }
        }
        return MergeEngine.mergeChunks(storage, serverId, targetDim, chunks);
    }

    private static int writeArchive(String dimension, List<ChunkData> chunks, Path outputFile) throws IOException {
        Path parent = outputFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(outputFile))) {
            out.write(MAGIC);
            out.writeInt(FORMAT_VERSION);
            writeString(out, dimension);
            out.writeLong(System.currentTimeMillis());
            out.writeInt(chunks.size());
            for (ChunkData chunk : chunks) {
                byte[] compressed = chunk.toCompressedBytes();
                out.writeInt(compressed.length);
                out.write(compressed);
            }
        }
        return chunks.size();
    }

    private static void validateHeader(DataInputStream in) throws IOException {
        byte[] magic = new byte[4];
        in.readFully(magic);
        if (!Arrays.equals(magic, MAGIC)) {
            throw new IOException("Invalid export file magic (expected OMEX)");
        }
        int version = in.readInt();
        if (version != FORMAT_VERSION) {
            throw new IOException("Unsupported export format version: " + version);
        }
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readUnsignedShort();
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
