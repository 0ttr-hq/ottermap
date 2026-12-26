package com.otterhq.ottermap.core.storage

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

class Lz4CodecTest {
    @Test
    fun roundTripsEmptyInput() {
        val empty = ByteArray(0)
        val compressed = Lz4Codec.compress(empty)
        assertEquals(0, compressed.size)
        assertArrayEquals(empty, Lz4Codec.decompress(compressed, 0))
        assertArrayEquals(empty, Lz4Codec.decompressWithLength(Lz4Codec.compressWithLength(empty)))
    }

    @Test
    fun roundTripsSmallInputs() {
        for (len in 1..32) {
            val data = ByteArray(len) { (it * 31 + 7).toByte() }
            val compressed = Lz4Codec.compress(data)
            assertArrayEquals(data, Lz4Codec.decompress(compressed, len))
            assertArrayEquals(data, Lz4Codec.decompressWithLength(Lz4Codec.compressWithLength(data)))
        }
    }

    @Test
    fun roundTripsHighlyRepetitiveOverlappingRleData() {
        val repeated = "ABCD".repeat(2048).encodeToByteArray()
        val compressed = Lz4Codec.compress(repeated)
        assertTrue(compressed.size < repeated.size / 4) {
            "Expected strong compression on repetitive data, got ${compressed.size}"
        }
        assertArrayEquals(repeated, Lz4Codec.decompress(compressed, repeated.size))

        val singleByte = ByteArray(4096) { 0x5A }
        assertArrayEquals(singleByte, Lz4Codec.decompressWithLength(Lz4Codec.compressWithLength(singleByte)))
    }

    @Test
    fun roundTripsRandomData() {
        val random = Random(123456L).nextBytes(8192)
        val compressed = Lz4Codec.compress(random)
        assertArrayEquals(random, Lz4Codec.decompress(compressed, random.size))
        assertArrayEquals(random, Lz4Codec.decompressWithLength(Lz4Codec.compressWithLength(random)))
    }

    @Test
    fun rejectsCorruptOrTruncatedPayloads() {
        assertThrows(IllegalArgumentException::class.java) { Lz4Codec.decompressWithLength(ByteArray(2)) }
        assertThrows(IllegalArgumentException::class.java) { Lz4Codec.decompress(byteArrayOf(0x10), 4) }
        assertThrows(IllegalArgumentException::class.java) { Lz4Codec.decompress(byteArrayOf(0x00, 0x05, 0x00), 8) }
        assertThrows(IllegalArgumentException::class.java) { Lz4Codec.decompress(ByteArray(0), 10) }
    }
}
