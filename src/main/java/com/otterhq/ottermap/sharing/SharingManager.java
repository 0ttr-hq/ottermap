package com.otterhq.ottermap.sharing;

import com.otterhq.ottermap.OtterMap;
import com.otterhq.ottermap.config.OtterMapConfig;
import com.otterhq.ottermap.storage.ChunkData;
import com.otterhq.ottermap.storage.Lz4Codec;
import com.otterhq.ottermap.storage.MapStorage;
import com.otterhq.ottermap.storage.MergeEngine;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * Manages client-side P2P map sharing via Fabric custom payload packets with LZ4 compression,
 * delta-only manifest negotiation, and rate-limited chunk streaming.
 */
public final class SharingManager {
    private static final int FRAME_SIZE = 24 * 1024;

    private final MapStorage storage;
    private final OtterMapConfig config;
    private final Supplier<String> serverIdSupplier;
    private final ExecutorService executor;

    private final Map<String, String> incomingRequests = new ConcurrentHashMap<>();
    private final Set<String> acceptedPeers = ConcurrentHashMap.newKeySet();
    private final Map<String, ManifestAssembly> pendingManifests = new ConcurrentHashMap<>();
    private final Map<String, Integer> receivedChunkCounts = new ConcurrentHashMap<>();

    public SharingManager(MapStorage storage, OtterMapConfig config, Supplier<String> serverIdSupplier) {
        this.storage = storage;
        this.config = config;
        this.serverIdSupplier = serverIdSupplier;
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ottermap-share");
            thread.setDaemon(true);
            return thread;
        });
    }

    public void registerReceiver() {
        ClientPlayNetworking.registerGlobalReceiver(MapPayload.ID, (payload, context) ->
                context.client().execute(() -> handleIncoming(context.client(), payload)));
    }

    public boolean initiateShare(MinecraftClient client, String targetPlayer) {
        if (!ClientPlayNetworking.canSend(MapPayload.ID)) {
            sendChat(client, "§cServer does not support OtterMap direct sharing. Use /ottermap export instead.");
            return false;
        }
        String normPeer = normalizePeer(targetPlayer);
        String dim = currentDimension(client);
        acceptedPeers.add(normPeer);
        ClientPlayNetworking.send(new MapPayload(
                MapPayload.MessageType.SHARE_REQUEST, targetPlayer, dim, 0, 1, new byte[0]));
        sendChat(client, "§aSent map share request to §f" + targetPlayer + "§a for §f" + dim + "§a.");
        return true;
    }

    public boolean acceptShare(MinecraftClient client, String fromPlayer) {
        String normPeer = normalizePeer(fromPlayer);
        String dim = incomingRequests.remove(normPeer);
        if (dim == null) {
            sendChat(client, "§cNo pending share request from §f" + fromPlayer + "§c.");
            return false;
        }
        if (!ClientPlayNetworking.canSend(MapPayload.ID)) {
            sendChat(client, "§cServer does not support OtterMap direct sharing.");
            return false;
        }
        acceptedPeers.add(normPeer);
        receivedChunkCounts.put(normPeer, 0);
        ClientPlayNetworking.send(new MapPayload(
                MapPayload.MessageType.SHARE_ACCEPT, fromPlayer, dim, 0, 1, new byte[0]));
        sendChat(client, "§aAccepted map share with §f" + fromPlayer + "§a. Exchanging manifests...");
        sendManifestAsync(client, fromPlayer, dim);
        return true;
    }

    public boolean denyShare(MinecraftClient client, String fromPlayer) {
        String normPeer = normalizePeer(fromPlayer);
        String dim = incomingRequests.remove(normPeer);
        if (dim == null) {
            sendChat(client, "§cNo pending share request from §f" + fromPlayer + "§c.");
            return false;
        }
        if (ClientPlayNetworking.canSend(MapPayload.ID)) {
            ClientPlayNetworking.send(new MapPayload(
                    MapPayload.MessageType.SHARE_DENY, fromPlayer, dim, 0, 1, new byte[0]));
        }
        sendChat(client, "§eDenied map share request from §f" + fromPlayer + "§e.");
        return true;
    }

    public void reset() {
        incomingRequests.clear();
        acceptedPeers.clear();
        pendingManifests.clear();
        receivedChunkCounts.clear();
    }

    public void shutdown() {
        reset();
        executor.shutdownNow();
    }

    private void handleIncoming(MinecraftClient client, MapPayload payload) {
        String peer = payload.peerName();
        String normPeer = normalizePeer(peer);
        String dim = MapStorage.normalizeDimensionId(payload.dimension());

        switch (payload.type()) {
            case SHARE_REQUEST -> {
                if (config.sharing.autoAccept) {
                    acceptedPeers.add(normPeer);
                    receivedChunkCounts.put(normPeer, 0);
                    ClientPlayNetworking.send(new MapPayload(
                            MapPayload.MessageType.SHARE_ACCEPT, peer, dim, 0, 1, new byte[0]));
                    sendChat(client, "§aAuto-accepted map share with §f" + peer + "§a (" + dim + ").");
                    sendManifestAsync(client, peer, dim);
                } else {
                    incomingRequests.put(normPeer, dim);
                    sendChat(client, "§e" + peer + " wants to share map data (" + dim
                            + "). Run §f/ottermap accept " + peer + "§e or §f/ottermap deny " + peer + "§e.");
                }
            }
            case SHARE_ACCEPT -> {
                if (!acceptedPeers.contains(normPeer)) {
                    return;
                }
                receivedChunkCounts.put(normPeer, 0);
                sendChat(client, "§a" + peer + " accepted your share request. Exchanging manifests...");
                sendManifestAsync(client, peer, dim);
            }
            case SHARE_DENY -> {
                acceptedPeers.remove(normPeer);
                sendChat(client, "§e" + peer + " declined your map share request.");
            }
            case MANIFEST -> {
                if (!acceptedPeers.contains(normPeer)) {
                    return;
                }
                handleManifestFrame(client, peer, normPeer, dim, payload);
            }
            case CHUNK_BATCH -> {
                if (!acceptedPeers.contains(normPeer)) {
                    return;
                }
                handleChunkBatch(client, peer, normPeer, dim, payload);
            }
            case SYNC_COMPLETE -> {
                // Process on executor to ensure all preceding CHUNK_BATCH tasks complete first.
                executor.execute(() -> {
                    int received = receivedChunkCounts.getOrDefault(normPeer, 0);
                    acceptedPeers.remove(normPeer);
                    pendingManifests.remove(normPeer);
                    String serverId = serverIdSupplier.get();
                    if (serverId != null && !serverId.isBlank()) {
                        try {
                            storage.updateLastSyncTimestamp(serverId, dim, peer, System.currentTimeMillis());
                        } catch (IOException ignored) {
                            // Best-effort metadata update.
                        }
                    }
                    int finalReceived = received;
                    client.execute(() ->
                            sendChat(client, "§aMap sync complete with §f" + peer + "§a (received " + finalReceived + " chunks)."));
                });
            }
            case ERROR -> {
                String msg = payload.data().length > 0
                        ? new String(payload.data(), StandardCharsets.UTF_8)
                        : "Unknown error";
                acceptedPeers.remove(normPeer);
                pendingManifests.remove(normPeer);
                sendChat(client, "§cMap share error with " + peer + ": " + msg);
            }
        }
    }

    private void sendManifestAsync(MinecraftClient client, String targetPeer, String dimension) {
        String serverId = serverIdSupplier.get();
        if (serverId == null || serverId.isBlank()) {
            return;
        }
        executor.execute(() -> {
            try {
                Map<Long, Long> manifest = storage.getDimensionManifest(serverId, dimension);
                byte[] compressed = encodeManifest(manifest);
                int totalFrames = Math.max(1, (compressed.length + FRAME_SIZE - 1) / FRAME_SIZE);
                for (int seq = 0; seq < totalFrames; seq++) {
                    int start = seq * FRAME_SIZE;
                    int end = Math.min(compressed.length, start + FRAME_SIZE);
                    byte[] frame = Arrays.copyOfRange(compressed, start, end);
                    MapPayload pkt = new MapPayload(
                            MapPayload.MessageType.MANIFEST, targetPeer, dimension, seq, totalFrames, frame);
                    client.execute(() -> {
                        if (ClientPlayNetworking.canSend(MapPayload.ID)) {
                            ClientPlayNetworking.send(pkt);
                        }
                    });
                    paceBytes(frame.length);
                }
            } catch (IOException ex) {
                OtterMap.LOGGER.warn("Failed sending manifest to {}: {}", targetPeer, ex.getMessage());
            }
        });
    }

    private void handleManifestFrame(
            MinecraftClient client,
            String peer,
            String normPeer,
            String dim,
            MapPayload payload
    ) {
        int total = Math.max(1, payload.total());
        int seq = payload.sequence();
        if (seq < 0 || seq >= total || total > 256) {
            return;
        }
        ManifestAssembly assembly = pendingManifests.computeIfAbsent(normPeer, k -> new ManifestAssembly(total));
        if (assembly.frames.length != total) {
            assembly = new ManifestAssembly(total);
            pendingManifests.put(normPeer, assembly);
        }
        assembly.addFrame(seq, payload.data());
        if (!assembly.isComplete()) {
            return;
        }
        pendingManifests.remove(normPeer);
        byte[] joined = assembly.combine();
        streamDeltaChunksAsync(client, peer, dim, joined);
    }

    private void streamDeltaChunksAsync(MinecraftClient client, String targetPeer, String dimension, byte[] manifestBytes) {
        String serverId = serverIdSupplier.get();
        if (serverId == null || serverId.isBlank()) {
            return;
        }
        executor.execute(() -> {
            try {
                Map<Long, Long> remoteManifest = decodeManifest(manifestBytes);
                Map<Long, Long> localManifest = storage.getDimensionManifest(serverId, dimension);
                List<Long> toSend = MergeEngine.computeChunksToSend(localManifest, remoteManifest);

                if (toSend.isEmpty()) {
                    sendOnClient(client, new MapPayload(
                            MapPayload.MessageType.SYNC_COMPLETE, targetPeer, dimension, 0, 1, new byte[0]));
                    return;
                }

                sendChatOnClient(client, "§7Sending §f" + toSend.size() + "§7 newer chunk(s) to §f" + targetPeer + "§7...");

                List<byte[]> batch = new ArrayList<>();
                int batchBytes = 4;
                int sentChunks = 0;
                int seq = 0;

                for (long packedPos : toSend) {
                    int cx = MapStorage.unpackChunkX(packedPos);
                    int cz = MapStorage.unpackChunkZ(packedPos);
                    Optional<ChunkData> opt = storage.getChunk(serverId, dimension, cx, cz);
                    if (opt.isEmpty()) {
                        continue;
                    }
                    byte[] compressedChunk = opt.get().toCompressedBytes();
                    if (compressedChunk.length + 8 > FRAME_SIZE) {
                        continue;
                    }
                    if (batchBytes + 4 + compressedChunk.length > FRAME_SIZE && !batch.isEmpty()) {
                        byte[] encoded = encodeBatch(batch);
                        sendOnClient(client, new MapPayload(
                                MapPayload.MessageType.CHUNK_BATCH, targetPeer, dimension, seq++, 0, encoded));
                        paceBytes(encoded.length);
                        sentChunks += batch.size();
                        batch.clear();
                        batchBytes = 4;
                        if (sentChunks % 64 == 0) {
                            int progress = sentChunks;
                            sendChatOnClient(client, "§7Progress: " + progress + "/" + toSend.size() + " chunks sent.");
                        }
                    }
                    batch.add(compressedChunk);
                    batchBytes += 4 + compressedChunk.length;
                }

                if (!batch.isEmpty()) {
                    byte[] encoded = encodeBatch(batch);
                    sendOnClient(client, new MapPayload(
                            MapPayload.MessageType.CHUNK_BATCH, targetPeer, dimension, seq, 0, encoded));
                    paceBytes(encoded.length);
                    sentChunks += batch.size();
                }

                sendOnClient(client, new MapPayload(
                        MapPayload.MessageType.SYNC_COMPLETE, targetPeer, dimension, seq + 1, seq + 1, new byte[0]));
                int finalSent = sentChunks;
                sendChatOnClient(client, "§aFinished sending §f" + finalSent + "§a chunk(s) to §f" + targetPeer + "§a.");
            } catch (IOException ex) {
                OtterMap.LOGGER.warn("Failed streaming chunks to {}: {}", targetPeer, ex.getMessage());
            }
        });
    }

    private void handleChunkBatch(
            MinecraftClient client,
            String peer,
            String normPeer,
            String dim,
            MapPayload payload
    ) {
        String serverId = serverIdSupplier.get();
        if (serverId == null || serverId.isBlank()) {
            return;
        }
        byte[] rawBatch = payload.data();
        executor.execute(() -> {
            try {
                List<ChunkData> chunks = decodeBatch(rawBatch);
                MergeEngine.MergeResult res = MergeEngine.mergeChunks(storage, serverId, dim, chunks);
                int total = receivedChunkCounts.merge(normPeer, res.added() + res.updated(), Integer::sum);
                if (total > 0 && total % 64 < chunks.size()) {
                    sendChatOnClient(client, "§7Received §f" + total + "§7 chunk(s) from §f" + peer + "§7...");
                }
            } catch (IOException ex) {
                OtterMap.LOGGER.warn("Failed decoding chunk batch from {}: {}", peer, ex.getMessage());
            }
        });
    }

    private void paceBytes(int bytes) {
        long rate = Math.max(8192L, config.sharing.maxTransferRate);
        long sleepNanos = (long) ((bytes / (double) rate) * 1_000_000_000.0);
        if (sleepNanos <= 100_000L) {
            return;
        }
        long millis = sleepNanos / 1_000_000L;
        int nanos = (int) (sleepNanos % 1_000_000L);
        try {
            Thread.sleep(millis, nanos);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static byte[] encodeManifest(Map<Long, Long> manifest) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(manifest.size() * 16 + 4);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(manifest.size());
            for (Map.Entry<Long, Long> entry : manifest.entrySet()) {
                out.writeLong(entry.getKey());
                out.writeLong(entry.getValue());
            }
        }
        return Lz4Codec.compressWithLength(baos.toByteArray());
    }

    private static Map<Long, Long> decodeManifest(byte[] compressed) throws IOException {
        byte[] raw;
        try {
            raw = Lz4Codec.decompressWithLength(compressed);
        } catch (IllegalArgumentException ex) {
            throw new IOException("Corrupt manifest payload", ex);
        }
        Map<Long, Long> manifest = new HashMap<>();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
            int count = in.readInt();
            if (count < 0 || count > 2_000_000) {
                throw new IOException("Invalid manifest count: " + count);
            }
            for (int i = 0; i < count; i++) {
                long pos = in.readLong();
                long ts = in.readLong();
                manifest.put(pos, ts);
            }
        }
        return manifest;
    }

    private static byte[] encodeBatch(List<byte[]> blobs) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(FRAME_SIZE);
        try (DataOutputStream out = new DataOutputStream(baos)) {
            out.writeInt(blobs.size());
            for (byte[] blob : blobs) {
                out.writeInt(blob.length);
                out.write(blob);
            }
        }
        return baos.toByteArray();
    }

    private static List<ChunkData> decodeBatch(byte[] raw) throws IOException {
        List<ChunkData> chunks = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
            int count = in.readInt();
            if (count < 0 || count > 1024) {
                throw new IOException("Invalid chunk batch count: " + count);
            }
            for (int i = 0; i < count; i++) {
                int len = in.readInt();
                if (len <= 0 || len > MapPayload.MAX_DATA_BYTES) {
                    throw new IOException("Invalid chunk blob size: " + len);
                }
                byte[] compressed = new byte[len];
                in.readFully(compressed);
                chunks.add(ChunkData.fromCompressedBytes(compressed));
            }
        }
        return chunks;
    }

    private static void sendOnClient(MinecraftClient client, MapPayload payload) {
        client.execute(() -> {
            if (ClientPlayNetworking.canSend(MapPayload.ID)) {
                ClientPlayNetworking.send(payload);
            }
        });
    }

    private static void sendChatOnClient(MinecraftClient client, String message) {
        client.execute(() -> sendChat(client, message));
    }

    private static void sendChat(MinecraftClient client, String message) {
        if (client.player != null) {
            client.player.sendMessage(Text.literal("§b[OtterMap] §r" + message), false);
        }
    }

    private static String currentDimension(MinecraftClient client) {
        if (client.world != null) {
            return MapStorage.normalizeDimensionId(client.world.getRegistryKey().getValue().toString());
        }
        return "overworld";
    }

    private static String normalizePeer(String peerName) {
        return peerName == null ? "" : peerName.trim().toLowerCase(Locale.ROOT);
    }

    private static final class ManifestAssembly {
        final byte[][] frames;
        int received;

        ManifestAssembly(int total) {
            this.frames = new byte[total][];
        }

        void addFrame(int index, byte[] data) {
            if (frames[index] == null) {
                received++;
            }
            frames[index] = data;
        }

        boolean isComplete() {
            return received == frames.length;
        }

        byte[] combine() {
            int totalLen = 0;
            for (byte[] frame : frames) {
                if (frame != null) {
                    totalLen += frame.length;
                }
            }
            byte[] merged = new byte[totalLen];
            int offset = 0;
            for (byte[] frame : frames) {
                if (frame != null) {
                    System.arraycopy(frame, 0, merged, offset, frame.length);
                    offset += frame.length;
                }
            }
            return merged;
        }
    }
}
