package com.nuvio.tv.core.tts

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin WSOLA (Waveform Similarity Overlap-Add) time-stretcher (`Lz26.f` parity).
 * Preserves vocal formant pitch while adapting speech duration to fit subtitle windows.
 */
object WsolaTimeStretcher {
    fun timeStretch(
        samples: FloatArray,
        sampleRate: Int,
        speedRatio: Float
    ): FloatArray {
        if (samples.isEmpty() || abs(speedRatio - 1.0f) < 0.015f) {
            return samples
        }

        val speed = speedRatio.coerceIn(0.65f, 2.0f)
        val winSize = max((sampleRate * 24) / 1000, 128).let { if (it % 2 == 0) it else it + 1 }
        val halfWin = winSize / 2
        val searchRadius = max((sampleRate * 6) / 1000, 24)

        if (samples.size < winSize + halfWin) {
            return samples
        }

        val expectedOutLen = ((samples.size - winSize) / speed).roundToInt() + winSize
        val out = FloatArray(max(expectedOutLen + winSize, winSize * 2))

        // Copy initial half-window cleanly
        System.arraycopy(samples, 0, out, 0, min(halfWin, samples.size))

        var outPos = 0
        var inExpected = 0.0
        val anaHop = halfWin * speed.toDouble()
        val corrStride = if (sampleRate >= 44100) 4 else 3

        while (true) {
            val naturalIdx = (inExpected + anaHop).roundToInt()
            if (naturalIdx + halfWin > samples.size) break

            val tailStart = outPos + halfWin
            if (tailStart + winSize >= out.size) break

            // Search around naturalIdx for best waveform alignment with previous overlap tail
            val prevOverlapStart = naturalIdx - (anaHop.roundToInt()) + halfWin
            val searchStart = max(0, naturalIdx - searchRadius)
            val searchEnd = min(samples.size - winSize, naturalIdx + searchRadius)

            var bestIdx = naturalIdx.coerceIn(0, samples.size - winSize)
            if (prevOverlapStart in 0..(samples.size - halfWin) && searchStart <= searchEnd) {
                val energyA = computeEnergy(out, tailStart, halfWin, corrStride)
                if (energyA > 1e-9f) {
                    var bestCorr = -1.0f
                    // Coarse-to-fine search: evaluate every COARSE_STEP samples first, then refine
                    // locally around the best alignment (~4-5x faster on 32-bit ARM CPUs).
                    val coarseStep = if (searchEnd - searchStart > 16) 4 else 1
                    var coarseBestIdx = bestIdx
                    var cand = searchStart
                    while (cand <= searchEnd) {
                        val corr = normalizedCorrelationWithEnergyA(
                            bufA = out,
                            offA = tailStart,
                            energyA = energyA,
                            bufB = samples,
                            offB = cand,
                            len = halfWin,
                            stride = corrStride
                        )
                        if (corr > bestCorr) {
                            bestCorr = corr
                            coarseBestIdx = cand
                        }
                        cand += coarseStep
                    }
                    bestIdx = coarseBestIdx
                    if (coarseStep > 1) {
                        val fineStart = max(searchStart, coarseBestIdx - coarseStep + 1)
                        val fineEnd = min(searchEnd, coarseBestIdx + coarseStep - 1)
                        for (fineCand in fineStart..fineEnd) {
                            if (fineCand == coarseBestIdx) continue
                            val corr = normalizedCorrelationWithEnergyA(
                                bufA = out,
                                offA = tailStart,
                                energyA = energyA,
                                bufB = samples,
                                offB = fineCand,
                                len = halfWin,
                                stride = corrStride
                            )
                            if (corr > bestCorr) {
                                bestCorr = corr
                                bestIdx = fineCand
                            }
                        }
                    }
                }
            }

            // Linear overlap-add crossfade on first half, direct copy on second half
            for (i in 0 until halfWin) {
                val fadeIn = i.toFloat() / halfWin.toFloat()
                val fadeOut = 1.0f - fadeIn
                val existing = out[tailStart + i]
                val incoming = samples[bestIdx + i]
                out[tailStart + i] = existing * fadeOut + incoming * fadeIn
            }
            System.arraycopy(samples, bestIdx + halfWin, out, tailStart + halfWin, halfWin)

            outPos += halfWin
            inExpected += anaHop
        }

        val validLength = (outPos + winSize).coerceIn(1, out.size)
        return out.copyOf(validLength)
    }

    private fun computeEnergy(
        buf: FloatArray,
        off: Int,
        len: Int,
        stride: Int
    ): Float {
        var energy = 0.0f
        var i = 0
        while (i < len) {
            val a = buf[off + i]
            energy += a * a
            i += stride
        }
        return energy
    }

    private fun normalizedCorrelationWithEnergyA(
        bufA: FloatArray,
        offA: Int,
        energyA: Float,
        bufB: FloatArray,
        offB: Int,
        len: Int,
        stride: Int
    ): Float {
        var dot = 0.0f
        var energyB = 0.0f
        var i = 0
        while (i < len) {
            val a = bufA[offA + i]
            val b = bufB[offB + i]
            dot += a * b
            energyB += b * b
            i += stride
        }
        val prod = energyA * energyB
        if (prod <= 1e-12f) return 0.0f
        return dot / sqrt(prod)
    }
}
