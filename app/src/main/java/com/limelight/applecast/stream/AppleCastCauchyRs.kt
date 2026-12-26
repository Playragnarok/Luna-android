package com.limelight.applecast.stream

/**
 * Bit-exact Sunshine-native Cauchy Reed-Solomon FEC over GF(2^8)
 * with primitive polynomial 0x11D (x^8 + x^4 + x^3 + x^2 + 1).
 *
 * Parity encoding coefficients: C[p, c] = gfInv(p xor (m + c))
 * for parity row p in 0..<m and data col c in 0..<k (where k + m <= 255).
 * Uses a precomputed 64 KB multiplication table for fast decoding on Android.
 */
object AppleCastCauchyRs {
    private const val PRIMITIVE_POLY = 0x11D

    private val expTable = IntArray(512)
    private val logTable = IntArray(256)
    private val mulTable = ByteArray(256 * 256)

    init {
        var x = 1
        for (i in 0 until 255) {
            expTable[i] = x
            logTable[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) {
                x = x xor PRIMITIVE_POLY
            }
        }
        for (i in 255 until 512) {
            expTable[i] = expTable[i - 255]
        }

        // Precompute 64 KB GF(2^8) multiply table
        for (a in 1 until 256) {
            val rowOffset = a shl 8
            val logA = logTable[a]
            for (b in 1 until 256) {
                mulTable[rowOffset or b] = expTable[logA + logTable[b]].toByte()
            }
        }
    }

    data class BlockSlice(
        val dataStart: Int,
        val k: Int
    )

    /** Balanced block partition matching host byte-for-byte. */
    fun blockSlice(totalDataChunks: Int, blockCount: Int, blockIndex: Int): BlockSlice {
        val base = totalDataChunks / blockCount
        val rem = totalDataChunks % blockCount
        val k = base + if (blockIndex < rem) 1 else 0
        val dataStart = blockIndex * base + minOf(blockIndex, rem)
        return BlockSlice(dataStart, k)
    }

    fun gfMul(a: Int, b: Int): Int {
        return mulTable[((a and 0xFF) shl 8) or (b and 0xFF)].toInt() and 0xFF
    }

    fun gfInv(a: Int): Int {
        val v = a and 0xFF
        require(v != 0) { "GF(2^8) inverse of zero" }
        return expTable[255 - logTable[v]]
    }

    fun parityCoeff(p: Int, c: Int, m: Int): Int {
        return gfInv(p xor (m + c))
    }

    /**
     * Encodes m parity shards of length shardSize from k data shards (used for verification/tests).
     */
    fun encodeParity(
        dataShards: Array<ByteArray>,
        m: Int,
        shardSize: Int = AppleCastProtocol.MAX_VIDEO_PAYLOAD_BYTES
    ): Array<ByteArray> {
        val k = dataShards.size
        require(k in 1..255 && m in 1..255 && k + m <= 255) { "Invalid RS parameters k=$k m=$m" }

        val parity = Array(m) { ByteArray(shardSize) }
        for (p in 0 until m) {
            val out = parity[p]
            for (c in 0 until k) {
                val coeff = parityCoeff(p, c, m)
                val src = dataShards[c]
                xorMulInto(out, src, src.size.coerceAtMost(shardSize), coeff)
            }
        }
        return parity
    }

    /**
     * Recovers missing data shards inside a single block of size k (with m parity shards).
     *
     * @param k number of data shards in block (1..255)
     * @param m number of parity shards in block (1..255, k + m <= 255)
     * @param dataShards array of length >= k; missing entries are null. Last chunk of frame may be shorter
     *                   than shardSize and is implicitly zero-padded during computation.
     * @param dataLengths actual valid lengths of each data shard (used so shorter tail chunks are zero-padded)
     * @param parityShards array of length >= m; missing entries are null.
     * @param shardSize fixed RS shard size (1160 bytes for Diana v1.1 video)
     * @return map of local data index (0..<k) -> recovered ByteArray of size shardSize, or null if unrecoverable.
     */
    fun recoverBlock(
        k: Int,
        m: Int,
        dataShards: Array<ByteArray?>,
        dataLengths: IntArray,
        parityShards: Array<ByteArray?>,
        shardSize: Int = AppleCastProtocol.MAX_VIDEO_PAYLOAD_BYTES
    ): Map<Int, ByteArray>? {
        if (k !in 1..255 || m !in 1..255 || k + m > 255) return null

        val missingIndices = ArrayList<Int>(m)
        val presentIndices = IntArray(k)       // data index c (0..<k) or parity index p (0..<m)
        val presentIsParity = BooleanArray(k)
        val presentBufs = arrayOfNulls<ByteArray>(k)
        val presentLens = IntArray(k)
        var presentCount = 0

        // Prefer all present data shards first
        for (c in 0 until k) {
            val buf = dataShards[c]
            if (buf != null) {
                presentIndices[presentCount] = c
                presentIsParity[presentCount] = false
                presentBufs[presentCount] = buf
                presentLens[presentCount] = dataLengths[c].coerceIn(0, shardSize)
                presentCount++
            } else {
                missingIndices.add(c)
            }
        }

        if (missingIndices.isEmpty()) return emptyMap()

        // Fill remaining slots up to k using available parity shards
        for (p in 0 until m) {
            if (presentCount == k) break
            val buf = parityShards[p] ?: continue
            if (buf.size < shardSize) continue
            presentIndices[presentCount] = p
            presentIsParity[presentCount] = true
            presentBufs[presentCount] = buf
            presentLens[presentCount] = shardSize
            presentCount++
        }

        if (presentCount < k) return null

        // Build k × k decoding matrix A
        val matrix = Array(k) { IntArray(k) }
        for (r in 0 until k) {
            if (!presentIsParity[r]) {
                matrix[r][presentIndices[r]] = 1
            } else {
                val p = presentIndices[r]
                val row = matrix[r]
                for (c in 0 until k) {
                    row[c] = parityCoeff(p, c, m)
                }
            }
        }

        val inv = invertMatrix(matrix, k) ?: return null

        // Recover only the missing data shards
        val recovered = LinkedHashMap<Int, ByteArray>(missingIndices.size)
        for (missingIdx in missingIndices) {
            val out = ByteArray(shardSize)
            val invRow = inv[missingIdx]
            for (s in 0 until k) {
                val coeff = invRow[s]
                if (coeff == 0) continue
                val src = presentBufs[s] ?: continue
                xorMulInto(out, src, presentLens[s], coeff)
            }
            recovered[missingIdx] = out
        }

        return recovered
    }

    /** Gauss-Jordan elimination over GF(2^8). Returns A^-1 or null if singular. */
    private fun invertMatrix(src: Array<IntArray>, n: Int): Array<IntArray>? {
        val aug = Array(n) { r ->
            val row = IntArray(n * 2)
            System.arraycopy(src[r], 0, row, 0, n)
            row[n + r] = 1
            row
        }

        for (col in 0 until n) {
            // Find pivot row
            var pivotRow = -1
            for (r in col until n) {
                if (aug[r][col] != 0) {
                    pivotRow = r
                    break
                }
            }
            if (pivotRow < 0) return null

            if (pivotRow != col) {
                val tmp = aug[col]
                aug[col] = aug[pivotRow]
                aug[pivotRow] = tmp
            }

            val pivot = aug[col][col]
            if (pivot != 1) {
                val invPivot = gfInv(pivot)
                val pRow = aug[col]
                val mulRowOffset = invPivot shl 8
                for (j in col until n * 2) {
                    val v = pRow[j]
                    if (v != 0) {
                        pRow[j] = mulTable[mulRowOffset or v].toInt() and 0xFF
                    }
                }
            }

            val pRow = aug[col]
            for (r in 0 until n) {
                if (r == col) continue
                val factor = aug[r][col]
                if (factor == 0) continue
                val tRow = aug[r]
                val mulRowOffset = factor shl 8
                for (j in col until n * 2) {
                    val pv = pRow[j]
                    if (pv != 0) {
                        tRow[j] = tRow[j] xor (mulTable[mulRowOffset or pv].toInt() and 0xFF)
                    }
                }
            }
        }

        return Array(n) { r ->
            IntArray(n) { c -> aug[r][n + c] }
        }
    }

    /** dst[i] ^= gfMul(src[i], coeff) for i in 0 until len (fast path for coeff == 0 or 1). */
    private fun xorMulInto(dst: ByteArray, src: ByteArray, len: Int, coeff: Int) {
        if (coeff == 0 || len <= 0) return
        if (coeff == 1) {
            var i = 0
            while (i + 3 < len) {
                dst[i] = (dst[i].toInt() xor src[i].toInt()).toByte()
                dst[i + 1] = (dst[i + 1].toInt() xor src[i + 1].toInt()).toByte()
                dst[i + 2] = (dst[i + 2].toInt() xor src[i + 2].toInt()).toByte()
                dst[i + 3] = (dst[i + 3].toInt() xor src[i + 3].toInt()).toByte()
                i += 4
            }
            while (i < len) {
                dst[i] = (dst[i].toInt() xor src[i].toInt()).toByte()
                i++
            }
            return
        }
        val tbl = mulTable
        val rowOffset = (coeff and 0xFF) shl 8
        var i = 0
        while (i + 3 < len) {
            val s0 = src[i].toInt() and 0xFF
            val s1 = src[i + 1].toInt() and 0xFF
            val s2 = src[i + 2].toInt() and 0xFF
            val s3 = src[i + 3].toInt() and 0xFF
            if (s0 != 0) dst[i] = (dst[i].toInt() xor tbl[rowOffset or s0].toInt()).toByte()
            if (s1 != 0) dst[i + 1] = (dst[i + 1].toInt() xor tbl[rowOffset or s1].toInt()).toByte()
            if (s2 != 0) dst[i + 2] = (dst[i + 2].toInt() xor tbl[rowOffset or s2].toInt()).toByte()
            if (s3 != 0) dst[i + 3] = (dst[i + 3].toInt() xor tbl[rowOffset or s3].toInt()).toByte()
            i += 4
        }
        while (i < len) {
            val s = src[i].toInt() and 0xFF
            if (s != 0) {
                dst[i] = (dst[i].toInt() xor tbl[rowOffset or s].toInt()).toByte()
            }
            i++
        }
    }
}
