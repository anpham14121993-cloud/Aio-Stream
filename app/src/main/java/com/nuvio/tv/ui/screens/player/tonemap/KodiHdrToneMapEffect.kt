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
 * Media3 [GlEffect] porting Kodi 21.2-Omega's Reinhard, ACES Filmic, and Hable tone-mapping operators
 * (`gles_tonemap.frag` / `ToneMappers.cpp`).
 *
 * Works accurately in both Media3 VideoFrameProcessor modes without ever double-applying inverse PQ:
 * - `useHdr = true` (HDR10 / Dolby Vision projector): Media3 feeds optical linear BT.2020 FP16 (`0..1 = 0..10000 nits`)
 *   and encodes back via PQ OETF downstream. Applying Kodi's curve in linear optical space lifts dim HDR10 midtones
 *   up into the projector's bright usable range while preserving BT.2020 gamut and rolling off highlights cleanly.
 * - `useHdr = false` (SDR display): Media3 feeds gamma-encoded BT.709 `[0..1]`; the shader applies Kodi's
 *   midtone & highlight curve in linear BT.709 and re-encodes gamma 2.2.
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
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 1) {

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
            val luminance = ToneMapLuminance.computeReferenceLuminance(meta)
            val reinhardP1 = ToneMapLuminance.reinhardParam(meta, userParam)
            // Lower projector target peak -> stronger lift for dim HDR10 PQ scenes.
            val peakNits = effect.targetPeakNits.takeIf { it in 50..1000 }?.toFloat() ?: 150f

            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            glProgram.setIntUniform("uMethod", methodCode)
            glProgram.setIntUniform("uUseHdrLinear", if (useHdr) 1 else 0)
            glProgram.setFloatUniform("uLuminance", luminance)
            glProgram.setFloatUniform("uToneParam", userParam)
            glProgram.setFloatUniform("uReinhardP1", reinhardP1)
            glProgram.setFloatUniform("uTargetPeakNits", peakNits)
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
        private const val VERTEX_SHADER = """
            #version 100
            attribute vec4 aFramePosition;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
            }
        """

        // Exact Kodi 21.2-Omega tone-mapping operators (Reinhard, ACES Filmic, Hable)
        // adapted to Media3's linear-optical HDR (useHdr=1) and gamma-2.2 SDR (useHdr=0) pipelines.
        private const val FRAGMENT_SHADER = """
            #version 100
            precision highp float;

            uniform sampler2D uTexSampler;
            uniform int uMethod;
            uniform int uUseHdrLinear;
            uniform float uLuminance;
            uniform float uToneParam;
            uniform float uReinhardP1;
            uniform float uTargetPeakNits;
            varying vec2 vTexSamplingCoord;

            const vec3 BT709_LUMA = vec3(0.2126, 0.7152, 0.0722);
            const vec3 BT2020_LUMA = vec3(0.2627, 0.6780, 0.0593);

            float reinhard(float x, float p1) {
                return x * (1.0 + x / (p1 * p1)) / (1.0 + x);
            }

            vec3 aces(vec3 x) {
                const float A = 2.51;
                const float B = 0.03;
                const float C = 2.43;
                const float D = 0.59;
                const float E = 0.14;
                return (x * (A * x + B)) / (x * (C * x + D) + E);
            }

            vec3 hable(vec3 x) {
                const float A = 0.15;
                const float B = 0.50;
                const float C = 0.10;
                const float D = 0.20;
                const float E = 0.02;
                const float F = 0.30;
                return ((x * (A * x + C * B) + D * E) / (x * (A * x + B) + D * F)) - E / F;
            }

            void main() {
                vec4 sampleColor = texture2D(uTexSampler, vTexSamplingCoord);
                if (uMethod == 0) {
                    gl_FragColor = sampleColor;
                    return;
                }

                if (uUseHdrLinear == 1) {
                    // Input is optical linear BT.2020 in [0..1] where 1.0 = 10000 nits.
                    // Media3 applies PQ OETF downstream, so we return optical linear BT.2020.
                    vec3 lin = max(sampleColor.rgb, vec3(0.0));
                    // Lower targetPeakNits (e.g. 100-150 nits projector) increases exposure lift cleanly.
                    float peakLift = clamp(200.0 / max(uTargetPeakNits, 60.0), 0.65, 2.5);
                    // Higher uToneParam lifts midtones brighter (1.0 = neutral, 1.2..1.5 = brighter shadows).
                    float exposure = (10000.0 / max(uLuminance, 100.0)) * clamp(uToneParam, 0.5, 2.0) * peakLift;
                    vec3 mapped;
                    if (uMethod == 1) {
                        vec3 scaled = lin * exposure;
                        float luma = dot(scaled, BT2020_LUMA);
                        float tm = reinhard(luma, max(uReinhardP1, 0.25));
                        mapped = (luma > 1e-5) ? (scaled * (tm / luma)) : scaled;
                    } else if (uMethod == 2) {
                        mapped = aces(lin * exposure * 1.15);
                    } else {
                        float wp = max(uLuminance / 100.0, 1.5);
                        mapped = hable(lin * exposure * wp) / hable(vec3(wp));
                    }
                    // Map display-referred [0..1] linear light into a bright 1000-nit PQ window (0.10 = 1000 nits)
                    // so HDR10 projectors display lifted midtones without clipping specular highlights.
                    vec3 outLinear = clamp(mapped, 0.0, 1.0) * 0.10;
                    gl_FragColor = vec4(outLinear, sampleColor.a);
                } else {
                    // Input is gamma 2.2 BT.709 SDR [0..1] (post Media3 PQ->BT.709).
                    vec3 rgb = max(sampleColor.rgb, vec3(0.0));
                    float gain = clamp(uToneParam, 0.5, 2.0);
                    vec3 outRgb;
                    if (uMethod == 1) {
                        vec3 lin = pow(rgb, vec3(2.2)) * gain;
                        float luma = dot(lin, BT709_LUMA);
                        float tm = reinhard(luma, max(uReinhardP1, 0.25));
                        vec3 mapped = (luma > 1e-5) ? (lin * (tm / luma)) : lin;
                        outRgb = pow(clamp(mapped, 0.0, 1.0), vec3(1.0 / 2.2));
                    } else if (uMethod == 2) {
                        vec3 lin = pow(rgb, vec3(2.2)) * (1.2 * gain);
                        outRgb = pow(clamp(aces(lin) * 1.15, 0.0, 1.0), vec3(1.0 / 2.2));
                    } else {
                        vec3 lin = pow(rgb, vec3(2.2)) * (1.35 * gain);
                        vec3 wp = vec3(1.5);
                        outRgb = pow(clamp(hable(lin * wp) / hable(wp), 0.0, 1.0), vec3(1.0 / 2.2));
                    }
                    gl_FragColor = vec4(clamp(outRgb, 0.0, 1.0), sampleColor.a);
                }
            }
        """
    }
}
