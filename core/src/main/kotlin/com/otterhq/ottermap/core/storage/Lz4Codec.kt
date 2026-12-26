package com.otterhq.ottermap.core.storage

/**
 * Pure Kotlin LZ4 block compressor and decompressor with optional 4-byte big-endian length framing.
 * Byte-compatible with the original OtterMap LZ4 implementation and zero external dependencies.
 */
object Lz4Codec {
    private const val MIN_MATCH = 4
    private const val LAST_LITERALS = 5
    private const val MF_LIMIT = 12
    private const val MAX_DISTANCE = 65535
    private const val HASH_LOG = 14
    private const val HASH_SIZE = 1 shl HASH_LOG
    private const val HASH_MULTIPLIER = 0x9E3779B1.toInt()
    private const val MAX_FRAME_SIZE = 64 * 1024 * 1024

    fun maxCompressedLength(inputLength: Int): Int = inputLength + (inputLength / 255) + 16

    fun compress(input: ByteArray): ByteArray {
        val length = input.size
        if (length == 0) return ByteArray(0)

        val out = ByteArray(maxCompressedLength(length))
        var dst = 0

        if (length < MF_LIMIT) {
            dst = writeLastLiterals(out, dst, input, 0, length)
            return out.copyOf(dst)
        }

        val hashTable = IntArray(HASH_SIZE) { -1 }
        val matchLimit = length - LAST_LITERALS
        val mfLimit = length - MF_LIMIT
        var anchor = 0
        var ip = 0

        while (ip <= mfLimit) {
            val value = readIntLE(input, ip)
            val h = hash(value)
            val match = hashTable[h]
            hashTable[h] = ip

            if (match < 0 || (ip - match) > MAX_DISTANCE || readIntLE(input, match) != value) {
                ip++
                continue
            }

            val litLen = ip - anchor
            val tokenPos = dst++
            val litToken = minOf(litLen, 15)
            if (litLen >= 15) {
                dst = writeLengthBytes(out, dst, litLen - 15)
            }
            input.copyInto(out, destinationOffset = dst, startIndex = anchor, endIndex = anchor + litLen)
            dst += litLen

            val offset = ip - match
            out[dst++] = (offset and 0xFF).toByte()
            out[dst++] = ((offset ushr 8) and 0xFF).toByte()

            var matchLen = MIN_MATCH
            while (ip + matchLen < matchLimit && input[match + matchLen] == input[ip + matchLen]) {
                matchLen++
            }

            val mlField = matchLen - MIN_MATCH
            val mlToken = minOf(mlField, 15)
            out[tokenPos] = ((litToken shl 4) or mlToken).toByte()
            if (mlField >= 15) {
                dst = writeLengthBytes(out, dst, mlField - 15)
            }

            ip += matchLen
            anchor = ip

            if (ip <= mfLimit) {
                val prevPos = ip - 2
                hashTable[hash(readIntLE(input, prevPos))] = prevPos
            }
        }

        dst = writeLastLiterals(out, dst, input, anchor, length - anchor)
        return out.copyOf(dst)
    }

    fun decompress(compressed: ByteArray, uncompressedLength: Int): ByteArray {
        require(uncompressedLength in 0..MAX_FRAME_SIZE) {
            "Invalid uncompressed length: $uncompressedLength"
        }
        if (uncompressedLength == 0) {
            require(compressed.isEmpty()) { "Expected empty compressed payload for zero length" }
            return ByteArray(0)
        }
        require(compressed.isNotEmpty()) { "Unexpected empty compressed input" }

        val out = ByteArray(uncompressedLength)
        var src = 0
        var dst = 0
        val srcLen = compressed.size

        while (src < srcLen) {
            val token = compressed[src++].toInt() and 0xFF

            var litLen = token ushr 4
            if (litLen == 15) {
                var add: Int
                do {
                    require(src < srcLen) { "Truncated LZ4 literal length" }
                    add = compressed[src++].toInt() and 0xFF
                    litLen += add
                    require(litLen in 0..(uncompressedLength - dst)) {
                        "LZ4 literal length exceeds output bounds"
                    }
                } while (add == 255)
            }

            require(litLen <= srcLen - src && litLen <= uncompressedLength - dst) {
                "LZ4 literal run out of bounds"
            }
            compressed.copyInto(out, destinationOffset = dst, startIndex = src, endIndex = src + litLen)
            src += litLen
            dst += litLen

            if (src == srcLen) break

            require(src + 2 <= srcLen) { "Truncated LZ4 match offset" }
            val offset = (compressed[src++].toInt() and 0xFF) or
                ((compressed[src++].toInt() and 0xFF) shl 8)
            require(offset in 1..dst) { "Invalid LZ4 match offset: $offset" }

            var matchLen = (token and 0x0F) + MIN_MATCH
            if ((token and 0x0F) == 15) {
                var add: Int
                do {
                    require(src < srcLen) { "Truncated LZ4 match length" }
                    add = compressed[src++].toInt() and 0xFF
                    matchLen += add
                    require(matchLen in 0..(uncompressedLength - dst)) {
                        "LZ4 match length exceeds output bounds"
                    }
                } while (add == 255)
            }

            require(matchLen <= uncompressedLength - dst) { "LZ4 match copy out of bounds" }

            // Byte-by-byte copy handles overlapping RLE matches where offset < matchLen.
            var matchPos = dst - offset
            for (i in 0 until matchLen) {
                out[dst++] = out[matchPos++]
            }
        }

        require(dst == uncompressedLength) {
            "LZ4 output length mismatch: expected $uncompressedLength, got $dst"
        }
        return out
    }

    fun compressWithLength(input: ByteArray): ByteArray {
        val compressed = compress(input)
        val framed = ByteArray(4 + compressed.size)
        val len = input.size
        framed[0] = ((len ushr 24) and 0xFF).toByte()
        framed[1] = ((len ushr 16) and 0xFF).toByte()
        framed[2] = ((len ushr 8) and 0xFF).toByte()
        framed[3] = (len and 0xFF).toByte()
        compressed.copyInto(framed, destinationOffset = 4)
        return framed
    }

    fun decompressWithLength(framed: ByteArray): ByteArray {
        require(framed.size >= 4) { "Invalid length-prefixed LZ4 payload" }
        val uncompressedLength = ((framed[0].toInt() and 0xFF) shl 24) or
            ((framed[1].toInt() and 0xFF) shl 16) or
            ((framed[2].toInt() and 0xFF) shl 8) or
            (framed[3].toInt() and 0xFF)
        require(uncompressedLength in 0..MAX_FRAME_SIZE) {
            "Invalid framed LZ4 length: $uncompressedLength"
        }
        val body = framed.copyOfRange(4, framed.size)
        return decompress(body, uncompressedLength)
    }

    private fun writeLastLiterals(out: ByteArray, startDst: Int, input: ByteArray, start: Int, litLen: Int): Int {
        var dst = startDst
        out[dst++] = (minOf(litLen, 15) shl 4).toByte()
        if (litLen >= 15) {
            dst = writeLengthBytes(out, dst, litLen - 15)
        }
        input.copyInto(out, destinationOffset = dst, startIndex = start, endIndex = start + litLen)
        return dst + litLen
    }

    private fun writeLengthBytes(out: ByteArray, startDst: Int, value: Int): Int {
        var dst = startDst
        var remaining = value
        while (remaining >= 255) {
            out[dst++] = 0xFF.toByte()
            remaining -= 255
        }
        out[dst++] = remaining.toByte()
        return dst
    }

    private fun readIntLE(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)

    private fun hash(value: Int): Int = (value * HASH_MULTIPLIER) ushr (32 - HASH_LOG)
}
