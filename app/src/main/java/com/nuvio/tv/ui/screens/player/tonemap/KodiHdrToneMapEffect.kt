package com.nuvio.tv.ui.screens.player.tonemap

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.nuvio.tv.data.local.HdrToneMapMethod

/**
 * High-performance Media3 [GlEffect] porting Kodi 21.2-Omega's Reinhard, ACES Filmic, and Hable
 * tone-mapping operators (`gles_tonemap.frag` / `ToneMappers.cpp`).
 *
 * Tuned specifically for TV Box / projector GPUs (such as Mali-G52 MC1 on MediaTek MT9669):
 * - Triple-buffered texture pool (`texturePoolCapacity = 3`) to prevent single-frame GPU stalls.
 * - Zero `pow()` calls in the fragment shader (`x * x` and `sqrt(x)` execute in 1 cycle on Mali).
 * - `mediump` (FP16) color math for 2x SIMD throughput on Bifrost/Valhall GPUs.
 * - All per-frame constants (exposure, white-point reciprocal, Hable white scale) precomputed on CPU.
 */
@OptIn(UnstableApi::class)
internal class KodiHdrToneMapEffect(
    initialMethod: HdrToneMapMethod,
    initialParam: Float = 1.0f,
    initialTargetPeakNits: Int = 150,
    initialHdrStaticInfo: ByteArray? = null
) : GlEffect {

    @Volatile var method: HdrToneMapMethod = initialMethod
    @Volatile var toneMapParam: Float = initialParam.coerceIn(0.5f, 2.0f)
    @Volatile var targetPeakNits: Int = initialTargetPeakNits.coerceIn(0, 1000)
    @Volatile var metadata: HdrStaticMetadata = ToneMapLuminance.parseCta861StaticInfo(initialHdrStaticInfo)

    fun updateMetadata(hdrStaticInfo: ByteArray?) {
        metadata = ToneMapLuminance.parseCta861StaticInfo(hdrStaticInfo)
    }

    fun updateParams(method: HdrToneMapMethod, param: Float, targetPeakNits: Int) {
        this.method = method
        this.toneMapParam = param.coerceIn(0.5f, 2.0f)
        this.targetPeakNits = targetPeakNits.coerceIn(0, 1000)
    }

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return KodiHdrToneMapShaderProgram(useHdr = useHdr, effect = this)
    }

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean =
        method == HdrToneMapMethod.OFF
}

@OptIn(UnstableApi::class)
private class KodiHdrToneMapShaderProgram(
    private val useHdr: Boolean,
    private val effect: KodiHdrToneMapEffect
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 3) {

    private val glProgram: GlProgram = try {
        GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
            setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
            )
        }
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(inputWidth, inputHeight)

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            val methodCode = when (effect.method) {
                HdrToneMapMethod.OFF -> 0
                HdrToneMapMethod.REINHARD -> 1
                HdrToneMapMethod.ACES,
                HdrToneMapMethod.SPLINE -> 2
                HdrToneMapMethod.HABLE,
                HdrToneMapMethod.BT2390 -> 3
            }
            val meta = effect.metadata
            val userParam = effect.toneMapParam.coerceIn(0.5f, 2.0f)
            val luminance = ToneMapLuminance.computeReferenceLuminance(meta).coerceAtLeast(100f)
            val reinhardP1 = ToneMapLuminance.reinhardParam(meta, userParam).coerceAtLeast(0.25f)
            val invReinhardP1Sq = 1.0f / (reinhardP1 * reinhardP1)
            val peakNits = effect.targetPeakNits.takeIf { it in 50..1000 }?.toFloat() ?: 150f
            val peakLift = (200.0f / peakNits.coerceAtLeast(60.0f)).coerceIn(0.65f, 2.5f)
            val hdrExposure = (10000.0f / luminance) * userParam * peakLift
            val sdrGain = userParam * peakLift.coerceIn(0.85f, 1.65f)
            val wp = if (useHdr) (luminance / 100.0f).coerceAtLeast(1.5f) else 1.5f
            val invHableWp = 1.0f / hableScalar(wp).coerceAtLeast(0.01f)

            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            glProgram.setIntUniform("uMethod", methodCode)
            glProgram.setIntUniform("uUseHdrLinear", if (useHdr) 1 else 0)
            glProgram.setFloatUniform("uExposure", if (useHdr) hdrExposure else sdrGain)
            glProgram.setFloatUniform("uInvReinhardP1Sq", invReinhardP1Sq)
            glProgram.setFloatUniform("uWhitePoint", wp)
            glProgram.setFloatUniform("uInvHableWp", invHableWp)
            glProgram.bindAttributesAndUniforms()

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try {
            glProgram.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    private companion object {
        private fun hableScalar(x: Float): Float {
            val a = 0.15f
            val b = 0.50f
            val c = 0.10f
            val d = 0.20f
            val e = 0.02f
            val f = 0.30f
            return ((x * (a * x + c * b) + d * e) / (x * (a * x + b) + d * f)) - e / f
        }

        private const val VERTEX_SHADER = """
            #version 100
            attribute vec4 aFramePosition;
            varying highp vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
            }
        """

        // Zero pow() shader with mediump FP16 color ALU for 2x throughput on Mali-G52 / TV Box GPUs.
        private const val FRAGMENT_SHADER = """
            #version 100
            precision mediump float;

            uniform sampler2D uTexSampler;
            uniform int uMethod;
            uniform int uUseHdrLinear;
            uniform float uExposure;
            uniform float uInvReinhardP1Sq;
            uniform float uWhitePoint;
            uniform float uInvHableWp;
            varying highp vec2 vTexSamplingCoord;

            const vec3 BT709_LUMA = vec3(0.2126, 0.7152, 0.0722);
            const vec3 BT2020_LUMA = vec3(0.2627, 0.6780, 0.0593);

            vec3 aces(vec3 x) {
                return (x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14);
            }

            vec3 hable(vec3 x) {
                return ((x * (0.15 * x + 0.05) + 0.004) / (x * (0.15 * x + 0.50) + 0.06)) - 0.06667;
            }

            void main() {
                vec4 sampleColor = texture2D(uTexSampler, vTexSamplingCoord);
                if (uMethod == 0) {
                    gl_FragColor = sampleColor;
                    return;
                }

                if (uUseHdrLinear == 1) {
                    vec3 lin = max(sampleColor.rgb, vec3(0.0)) * uExposure;
                    vec3 mapped;
                    if (uMethod == 1) {
                        float luma = dot(lin, BT2020_LUMA);
                        float tm = luma * (1.0 + luma * uInvReinhardP1Sq) / (1.0 + luma);
                        mapped = (luma > 1e-4) ? (lin * (tm / luma)) : lin;
                    } else if (uMethod == 2) {
                        mapped = aces(lin * 1.15);
                    } else {
                        mapped = hable(lin * uWhitePoint) * uInvHableWp;
                    }
                    gl_FragColor = vec4(clamp(mapped, 0.0, 1.0) * 0.10, sampleColor.a);
                } else {
                    // Gamma ~2.0 fast path (x*x / sqrt): avoids 6x pow() per pixel on Mali-G52.
                    vec3 rgb = max(sampleColor.rgb, vec3(0.0));
                    vec3 lin = (rgb * rgb) * uExposure;
                    vec3 mapped;
                    if (uMethod == 1) {
                        float luma = dot(lin, BT709_LUMA);
                        float tm = luma * (1.0 + luma * uInvReinhardP1Sq) / (1.0 + luma);
                        mapped = (luma > 1e-4) ? (lin * (tm / luma)) : lin;
                    } else if (uMethod == 2) {
                        mapped = aces(lin * 1.20) * 1.15;
                    } else {
                        mapped = hable(lin * (1.35 * uWhitePoint)) * uInvHableWp;
                    }
                    gl_FragColor = vec4(sqrt(clamp(mapped, 0.0, 1.0)), sampleColor.a);
                }
            }
        """
    }
}
