package com.otterhq.ottermap.core.sharing

object Fragmenter {
    const val FRAME_SIZE = 24 * 1024
    const val MAX_FRAMES = 256

    fun split(payload: ByteArray, frameSize: Int = FRAME_SIZE): List<ByteArray> {
        require(frameSize > 0) { "frameSize must be positive" }
        if (payload.isEmpty()) return listOf(ByteArray(0))
        val total = (payload.size + frameSize - 1) / frameSize
        return List(total) { seq ->
            val start = seq * frameSize
            val end = minOf(payload.size, start + frameSize)
            payload.copyOfRange(start, end)
        }
    }

    class ManifestAssembler(val totalFrames: Int) {
        private val frames = arrayOfNulls<ByteArray>(totalFrames)
        private var receivedCount = 0

        fun addFrame(sequence: Int, data: ByteArray) {
            if (sequence !in frames.indices) return
            if (frames[sequence] == null) receivedCount++
            frames[sequence] = data
        }

        val isComplete: Boolean get() = receivedCount == frames.size

        fun combine(): ByteArray {
            val totalLen = frames.sumOf { it?.size ?: 0 }
            val merged = ByteArray(totalLen)
            var offset = 0
            for (frame in frames) {
                if (frame != null) {
                    frame.copyInto(merged, destinationOffset = offset)
                    offset += frame.size
                }
            }
            return merged
        }
    }
}
