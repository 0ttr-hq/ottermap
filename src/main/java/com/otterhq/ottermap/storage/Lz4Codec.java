package com.otterhq.ottermap.storage;

import java.util.Arrays;

/**
 * Pure Java LZ4 block compressor and decompressor with optional length-prefixed framing.
 * Zero external dependencies to keep the mod jar small.
 */
public final class Lz4Codec {
    private static final int MIN_MATCH = 4;
    private static final int LAST_LITERALS = 5;
    private static final int MF_LIMIT = 12;
    private static final int MAX_DISTANCE = 65535;
    private static final int HASH_LOG = 14;
    private static final int HASH_SIZE = 1 << HASH_LOG;
    private static final int HASH_MULTIPLIER = 0x9E3779B1;
    private static final int MAX_FRAME_SIZE = 64 * 1024 * 1024;

    private Lz4Codec() {
    }

    /**
     * Compresses raw bytes using the LZ4 block format.
     */
    public static byte[] compress(byte[] input) {
        if (input == null) {
            throw new IllegalArgumentException("Input must not be null");
        }
        int length = input.length;
        if (length == 0) {
            return new byte[0];
        }

        int maxOut = maxCompressedLength(length);
        byte[] out = new byte[maxOut];
        int dst = 0;

        if (length < MF_LIMIT) {
            dst = writeLastLiterals(out, dst, input, 0, length);
            return Arrays.copyOf(out, dst);
        }

        int[] hashTable = new int[HASH_SIZE];
        Arrays.fill(hashTable, -1);

        int matchLimit = length - LAST_LITERALS;
        int mfLimit = length - MF_LIMIT;
        int anchor = 0;
        int ip = 0;

        while (ip <= mfLimit) {
            int val = readIntLE(input, ip);
            int hash = hash(val);
            int match = hashTable[hash];
            hashTable[hash] = ip;

            if (match < 0 || (ip - match) > MAX_DISTANCE || readIntLE(input, match) != val) {
                ip++;
                continue;
            }

            int litLen = ip - anchor;
            int tokenPos = dst++;
            int litToken = Math.min(litLen, 15);
            if (litLen >= 15) {
                dst = writeLengthBytes(out, dst, litLen - 15);
            }
            System.arraycopy(input, anchor, out, dst, litLen);
            dst += litLen;

            int offset = ip - match;
            out[dst++] = (byte) (offset & 0xFF);
            out[dst++] = (byte) ((offset >>> 8) & 0xFF);

            int matchLen = MIN_MATCH;
            while (ip + matchLen < matchLimit && input[match + matchLen] == input[ip + matchLen]) {
                matchLen++;
            }

            int mlField = matchLen - MIN_MATCH;
            int mlToken = Math.min(mlField, 15);
            out[tokenPos] = (byte) ((litToken << 4) | mlToken);
            if (mlField >= 15) {
                dst = writeLengthBytes(out, dst, mlField - 15);
            }

            ip += matchLen;
            anchor = ip;

            if (ip <= mfLimit) {
                int prevPos = ip - 2;
                hashTable[hash(readIntLE(input, prevPos))] = prevPos;
            }
        }

        dst = writeLastLiterals(out, dst, input, anchor, length - anchor);
        return Arrays.copyOf(out, dst);
    }

    /**
     * Decompresses an LZ4 block into an array of the exact expected uncompressed length.
     */
    public static byte[] decompress(byte[] compressed, int uncompressedLength) {
        if (compressed == null) {
            throw new IllegalArgumentException("Compressed input must not be null");
        }
        if (uncompressedLength < 0 || uncompressedLength > MAX_FRAME_SIZE) {
            throw new IllegalArgumentException("Invalid uncompressed length: " + uncompressedLength);
        }
        if (uncompressedLength == 0) {
            if (compressed.length != 0) {
                throw new IllegalArgumentException("Expected empty compressed payload for zero length");
            }
            return new byte[0];
        }
        if (compressed.length == 0) {
            throw new IllegalArgumentException("Unexpected empty compressed input");
        }

        byte[] out = new byte[uncompressedLength];
        int src = 0;
        int dst = 0;
        int srcLen = compressed.length;

        while (src < srcLen) {
            int token = compressed[src++] & 0xFF;

            int litLen = token >>> 4;
            if (litLen == 15) {
                int add;
                do {
                    if (src >= srcLen) {
                        throw new IllegalArgumentException("Truncated LZ4 literal length");
                    }
                    add = compressed[src++] & 0xFF;
                    litLen += add;
                    if (litLen < 0 || litLen > uncompressedLength - dst) {
                        throw new IllegalArgumentException("LZ4 literal length exceeds output bounds");
                    }
                } while (add == 255);
            }

            if (litLen > srcLen - src || litLen > uncompressedLength - dst) {
                throw new IllegalArgumentException("LZ4 literal run out of bounds");
            }
            System.arraycopy(compressed, src, out, dst, litLen);
            src += litLen;
            dst += litLen;

            if (src == srcLen) {
                break;
            }

            if (src + 2 > srcLen) {
                throw new IllegalArgumentException("Truncated LZ4 match offset");
            }
            int offset = (compressed[src++] & 0xFF) | ((compressed[src++] & 0xFF) << 8);
            if (offset <= 0 || offset > dst) {
                throw new IllegalArgumentException("Invalid LZ4 match offset: " + offset);
            }

            int matchLen = (token & 0x0F) + MIN_MATCH;
            if ((token & 0x0F) == 15) {
                int add;
                do {
                    if (src >= srcLen) {
                        throw new IllegalArgumentException("Truncated LZ4 match length");
                    }
                    add = compressed[src++] & 0xFF;
                    matchLen += add;
                    if (matchLen < 0 || matchLen > uncompressedLength - dst) {
                        throw new IllegalArgumentException("LZ4 match length exceeds output bounds");
                    }
                } while (add == 255);
            }

            if (matchLen > uncompressedLength - dst) {
                throw new IllegalArgumentException("LZ4 match copy out of bounds");
            }

            // Byte-by-byte copy handles overlapping RLE matches where offset < matchLen.
            int matchPos = dst - offset;
            for (int i = 0; i < matchLen; i++) {
                out[dst++] = out[matchPos++];
            }
        }

        if (dst != uncompressedLength) {
            throw new IllegalArgumentException(
                    "LZ4 output length mismatch: expected " + uncompressedLength + ", got " + dst);
        }
        return out;
    }

    /**
     * Compresses input and prepends the 4-byte big-endian uncompressed length header.
     */
    public static byte[] compressWithLength(byte[] input) {
        byte[] compressed = compress(input);
        byte[] framed = new byte[4 + compressed.length];
        int len = input.length;
        framed[0] = (byte) ((len >>> 24) & 0xFF);
        framed[1] = (byte) ((len >>> 16) & 0xFF);
        framed[2] = (byte) ((len >>> 8) & 0xFF);
        framed[3] = (byte) (len & 0xFF);
        System.arraycopy(compressed, 0, framed, 4, compressed.length);
        return framed;
    }

    /**
     * Decompresses a payload produced by {@link #compressWithLength(byte[])}.
     */
    public static byte[] decompressWithLength(byte[] framed) {
        if (framed == null || framed.length < 4) {
            throw new IllegalArgumentException("Invalid length-prefixed LZ4 payload");
        }
        int uncompressedLength = ((framed[0] & 0xFF) << 24)
                | ((framed[1] & 0xFF) << 16)
                | ((framed[2] & 0xFF) << 8)
                | (framed[3] & 0xFF);
        if (uncompressedLength < 0 || uncompressedLength > MAX_FRAME_SIZE) {
            throw new IllegalArgumentException("Invalid framed LZ4 length: " + uncompressedLength);
        }
        byte[] body = Arrays.copyOfRange(framed, 4, framed.length);
        return decompress(body, uncompressedLength);
    }

    public static int maxCompressedLength(int inputLength) {
        return inputLength + (inputLength / 255) + 16;
    }

    private static int writeLastLiterals(byte[] out, int dst, byte[] input, int start, int litLen) {
        int token = Math.min(litLen, 15) << 4;
        out[dst++] = (byte) token;
        if (litLen >= 15) {
            dst = writeLengthBytes(out, dst, litLen - 15);
        }
        System.arraycopy(input, start, out, dst, litLen);
        return dst + litLen;
    }

    private static int writeLengthBytes(byte[] out, int dst, int value) {
        int remaining = value;
        while (remaining >= 255) {
            out[dst++] = (byte) 0xFF;
            remaining -= 255;
        }
        out[dst++] = (byte) remaining;
        return dst;
    }

    private static int readIntLE(byte[] buf, int offset) {
        return (buf[offset] & 0xFF)
                | ((buf[offset + 1] & 0xFF) << 8)
                | ((buf[offset + 2] & 0xFF) << 16)
                | ((buf[offset + 3] & 0xFF) << 24);
    }

    private static int hash(int value) {
        return (value * HASH_MULTIPLIER) >>> (32 - HASH_LOG);
    }
}
