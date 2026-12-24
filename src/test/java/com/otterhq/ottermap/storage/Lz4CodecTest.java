package com.otterhq.ottermap.storage;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Lz4CodecTest {

    @Test
    void roundTripsEmptyInput() {
        byte[] empty = new byte[0];
        byte[] compressed = Lz4Codec.compress(empty);
        assertEquals(0, compressed.length);
        assertArrayEquals(empty, Lz4Codec.decompress(compressed, 0));

        byte[] framed = Lz4Codec.compressWithLength(empty);
        assertArrayEquals(empty, Lz4Codec.decompressWithLength(framed));
    }

    @Test
    void roundTripsSmallInputs() {
        for (int len = 1; len <= 32; len++) {
            byte[] data = new byte[len];
            for (int i = 0; i < len; i++) {
                data[i] = (byte) (i * 31 + 7);
            }
            byte[] compressed = Lz4Codec.compress(data);
            assertArrayEquals(data, Lz4Codec.decompress(compressed, len));
            assertArrayEquals(data, Lz4Codec.decompressWithLength(Lz4Codec.compressWithLength(data)));
        }
    }

    @Test
    void roundTripsHighlyRepetitiveOverlappingRleData() {
        byte[] repeated = "ABCD".repeat(2048).getBytes(StandardCharsets.UTF_8);
        byte[] compressed = Lz4Codec.compress(repeated);
        assertTrue(compressed.length < repeated.length / 4,
                "Expected strong compression on repetitive data, got " + compressed.length);
        assertArrayEquals(repeated, Lz4Codec.decompress(compressed, repeated.length));

        byte[] singleByte = new byte[4096];
        for (int i = 0; i < singleByte.length; i++) {
            singleByte[i] = 0x5A;
        }
        byte[] framed = Lz4Codec.compressWithLength(singleByte);
        assertArrayEquals(singleByte, Lz4Codec.decompressWithLength(framed));
    }

    @Test
    void roundTripsRandomDataAndChunkPayload() {
        Random rng = new Random(123456L);
        byte[] random = new byte[8192];
        rng.nextBytes(random);
        byte[] compressed = Lz4Codec.compress(random);
        assertArrayEquals(random, Lz4Codec.decompress(compressed, random.length));
        assertArrayEquals(random, Lz4Codec.decompressWithLength(Lz4Codec.compressWithLength(random)));
    }

    @Test
    void rejectsCorruptOrTruncatedPayloads() {
        assertThrows(IllegalArgumentException.class, () -> Lz4Codec.decompressWithLength(new byte[2]));
        assertThrows(IllegalArgumentException.class, () -> Lz4Codec.decompress(new byte[]{0x10}, 4));
        assertThrows(IllegalArgumentException.class, () -> Lz4Codec.decompress(new byte[]{0x00, 0x05, 0x00}, 8));
        assertThrows(IllegalArgumentException.class, () -> Lz4Codec.decompress(new byte[0], 10));
    }
}
