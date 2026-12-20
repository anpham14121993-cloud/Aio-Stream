package com.nuvio.tv.core.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.BundledHlsMediaChunkExtractor
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import com.nuvio.tv.core.player.dvmkv.MatroskaExtractor as DvMatroskaExtractor
import com.nuvio.tv.data.local.Vs10Mode
import com.nuvio.tv.data.local.Vs10Preset
import com.nuvio.tv.ui.screens.player.PlaybackVideoColorTransfer
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * App-level Dolby Vision Profile 7 to 8.1 conversion that needs no forked Media3.
 *
 * It wraps a stock [ExtractorsFactory] and, for video tracks of containers whose
 * RPU rides in-band as NAL units (MP4 / fMP4 = length-delimited, TS = Annex-B),
 * intercepts the sample stream at the [TrackOutput] level and rewrites the
 * Dolby Vision RPU NAL (type 62) via [DoviBridge], drops the enhancement-layer
 * NAL units, and rewrites the codec string (dvhe.07 becomes dvhe.08).
 *
 * Matroska is special for two reasons:
 * 1. DV7 RPU arrives as BlockAdditional data that stock Media3 discards before
 *    any TrackOutput, so MKV swaps in the vendored
 *    [com.nuvio.tv.core.player.dvmkv.MatroskaExtractor] for RPU transform.
 * 2. That same vendored extractor sniffs the first DTS sample to distinguish
 *    core DTS vs DTS-HD MA / DTS:X (mkvmerge tags every DTS variant as A_DTS;
 *    stock media3 maps that to core DTS with no inspection). The Matroska swap
 *    is therefore unconditional — even when DV conversion is inactive — so
 *    native-DV / policy-OFF boxes still get correct HD audio mime for bitstream.
 *
 * For any non-DV7 content (or when [config] is inactive) every non-Matroska
 * wrapper is a strict pass-through, so normal playback of all formats is unaffected.
 */
@UnstableApi
internal class DolbyVisionExtractorsFactory(
    private val delegate: ExtractorsFactory,
    private val config: DolbyVisionConversionConfig,
    private val stripDvRpu: Boolean = false,
    private val stripHdr10PlusSei: Boolean = false,
    private val injectHdr10Sei: Boolean = false,
    autoSyncObservesText: Boolean = false,
    private val vs10Mode: Vs10Mode = Vs10Mode.OFF,
    private val vs10Preset: Vs10Preset = Vs10Preset.VS10_PUNCH,
    vs10LiveConfig: Vs10LiveConfig? = null
) : ExtractorsFactory {

    private val activeVs10Config = vs10LiveConfig ?: Vs10LiveConfig(
        Vs10RuntimeSnapshot.from(vs10Mode, vs10Preset)
    )

    private val subtitleParsers =
        RenderTimeSubtitles.extractionParsers(DefaultSubtitleParserFactory(), autoSyncObservesText)

    override fun createExtractors(): Array<Extractor> =
        delegate.createExtractors().map(::wrap).toTypedArray()

    override fun createExtractors(
        uri: Uri,
        responseHeaders: Map<String, List<String>>
    ): Array<Extractor> =
        delegate.createExtractors(uri, responseHeaders).map(::wrap).toTypedArray()

    private fun wrap(extractor: Extractor): Extractor {
        val wrapped = wrapForDolbyVision(extractor)
        return if (extractor.javaClass.name == Mp4ChaptersExtractor.STOCK_MP4_EXTRACTOR) {
            Mp4ChaptersExtractor(wrapped)
        } else {
            wrapped
        }
    }

    private fun wrapForDolbyVision(extractor: Extractor): Extractor {
        // Matroska is swapped unconditionally: the vendored
        // extractor carries the DTS-HD MA / DTS:X first-sample sniff (mkvmerge
        // writes A_DTS for every DTS variant; stock media3 1.8 maps that to core
        // DTS with no inspection). The devices most likely to bitstream HD audio
        // are native-DV7 boxes where the policy resolves to OFF, and without the
        // sniff they would negotiate core DTS for DTS-HD content. With an
        // inactive config the transformer's shouldTransform() returns false,
        // so non-DV HEVC samples stream through
        // the stock write path at no extra cost.
        if (extractor.javaClass.name == STOCK_MATROSKA_EXTRACTOR) {
            val mkv = DvMatroskaExtractor(
                subtitleParsers,
                /* flags= */ 0,
                DolbyVisionMatroskaTransformer(
                    config = config,
                    stripRpuOnly = stripDvRpu && !config.active,
                    stripHdr10PlusSei = stripHdr10PlusSei,
                    injectHdr10Sei = injectHdr10Sei,
                    vs10Mode = vs10Mode,
                    vs10Preset = vs10Preset,
                    vs10LiveConfig = activeVs10Config
                )
            )
            // On the MKV strip path the base layer is HDR10 but its Format
            // carries no colorInfo; wrap so the video Format is tagged HDR10 and
            // the display switches to HDR mode. Convert path is untouched (it
            // outputs DV, whose own decoder path signals HDR).
            return if (stripDvRpu && !config.active) HdrColorSignalingExtractor(mkv) else mkv
        }
        val vs10Active = activeVs10Config.current.let { it.hdr10OrPlusActive || it.nativeDvActive }
        if (!config.active && !stripDvRpu && !stripHdr10PlusSei && !vs10Active) return extractor
        val nalFormat = nalFormatFor(extractor) ?: return extractor
        return DolbyVisionExtractor(
            delegate = extractor,
            config = config,
            nalFormat = nalFormat,
            stripDvRpu = stripDvRpu,
            stripHdr10PlusSei = stripHdr10PlusSei,
            vs10LiveConfig = activeVs10Config
        )
    }

    private fun nalFormatFor(extractor: Extractor): NalFormat? {
        val name = extractor.javaClass.name
        return when {
            // RPU is in-band in the sample for these containers, so reachable here.
            name.contains("FragmentedMp4Extractor") -> NalFormat.LENGTH_DELIMITED
            name.contains("Mp4Extractor") -> NalFormat.LENGTH_DELIMITED
            name.contains("TsExtractor") -> NalFormat.ANNEX_B
            else -> null
        }
    }

    private companion object {
        const val STOCK_MATROSKA_EXTRACTOR = "androidx.media3.extractor.mkv.MatroskaExtractor"
    }
}

/**
 * HLS ([HlsMediaSource]) counterpart of [DolbyVisionExtractorsFactory].
 *
 * Media3's [androidx.media3.exoplayer.source.DefaultMediaSourceFactory] ignores custom
 * [ExtractorsFactory] instances for HLS (`.m3u8`) streams and always routes them through
 * [DefaultHlsExtractorFactory]. Wrapping [HlsExtractorFactory] intercepts video tracks from
 * both MPEG-TS (`.ts`, Annex-B) and fMP4 (`.m4s`/`.mp4`, length-delimited) HLS chunks through
 * [DolbyVisionExtractorOutput] / [NativeOptimizedVideoTrackOutput], enabling VS10 HDR10/HDR10+
 * to Dolby Vision 8.1 RPU injection and native DV L2 trim rewriting on HLS streams.
 */
@UnstableApi
internal class DolbyVisionHlsExtractorFactory(
    private val delegate: HlsExtractorFactory = DefaultHlsExtractorFactory(),
    private val config: DolbyVisionConversionConfig,
    private val stripDvRpu: Boolean = false,
    private val stripHdr10PlusSei: Boolean = false,
    private val vs10Mode: Vs10Mode = Vs10Mode.OFF,
    private val vs10Preset: Vs10Preset = Vs10Preset.VS10_PUNCH,
    vs10LiveConfig: Vs10LiveConfig? = null,
    private val nalFormatResolver: (HlsMediaChunkExtractor) -> NalFormat? = ::resolveHlsChunkNalFormat
) : HlsExtractorFactory {

    private val activeVs10Config = vs10LiveConfig ?: Vs10LiveConfig(
        Vs10RuntimeSnapshot.from(vs10Mode, vs10Preset)
    )

    @Throws(IOException::class)
    override fun createExtractor(
        uri: Uri,
        format: Format,
        muxedCaptionFormats: List<Format>?,
        timestampAdjuster: TimestampAdjuster,
        responseHeaders: Map<String, List<String>>,
        sniffingExtractorInput: ExtractorInput,
        playerId: PlayerId
    ): HlsMediaChunkExtractor {
        val chunkExtractor = delegate.createExtractor(
            uri,
            format,
            muxedCaptionFormats,
            timestampAdjuster,
            responseHeaders,
            sniffingExtractorInput,
            playerId
        )
        val vs10Active = activeVs10Config.current.let { it.hdr10OrPlusActive || it.nativeDvActive }
        if (!config.active && !stripDvRpu && !stripHdr10PlusSei && !vs10Active) return chunkExtractor
        if (chunkExtractor.isPackedAudioExtractor) return chunkExtractor
        val nalFormat = nalFormatResolver(chunkExtractor) ?: return chunkExtractor
        return DolbyVisionHlsMediaChunkExtractor(
            delegate = chunkExtractor,
            config = config,
            nalFormat = nalFormat,
            stripDvRpu = stripDvRpu,
            stripHdr10PlusSei = stripHdr10PlusSei,
            vs10LiveConfig = activeVs10Config
        )
    }

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): HlsExtractorFactory {
        delegate.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }

    override fun experimentalParseSubtitlesDuringExtraction(
        parseSubtitlesDuringExtraction: Boolean
    ): HlsExtractorFactory {
        delegate.experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction)
        return this
    }

    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(
        codecsToParseWithinGopSampleDependencies: Int
    ): HlsExtractorFactory {
        delegate.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies)
        return this
    }

    override fun getOutputTextFormat(sourceFormat: Format): Format =
        delegate.getOutputTextFormat(sourceFormat)

    private companion object {
        private val bundledExtractorField by lazy {
            runCatching {
                BundledHlsMediaChunkExtractor::class.java.getDeclaredField("extractor").apply {
                    isAccessible = true
                }
            }.getOrNull()
        }

        fun resolveHlsChunkNalFormat(chunkExtractor: HlsMediaChunkExtractor): NalFormat? {
            if (chunkExtractor.isPackedAudioExtractor) return null
            val inner = if (chunkExtractor is BundledHlsMediaChunkExtractor) {
                runCatching { bundledExtractorField?.get(chunkExtractor) as? Extractor }.getOrNull()
            } else {
                null
            }
            val underlying = inner?.underlyingImplementation ?: inner ?: return null
            val name = underlying.javaClass.name
            return when {
                name.contains("FragmentedMp4Extractor") -> NalFormat.LENGTH_DELIMITED
                name.contains("Mp4Extractor") -> NalFormat.LENGTH_DELIMITED
                name.contains("TsExtractor") -> NalFormat.ANNEX_B
                else -> null
            }
        }
    }
}

@UnstableApi
private class DolbyVisionHlsMediaChunkExtractor(
    private val delegate: HlsMediaChunkExtractor,
    private val config: DolbyVisionConversionConfig,
    private val nalFormat: NalFormat,
    private val stripDvRpu: Boolean,
    private val stripHdr10PlusSei: Boolean,
    private val vs10LiveConfig: Vs10LiveConfig
) : HlsMediaChunkExtractor {

    override fun init(extractorOutput: ExtractorOutput) {
        delegate.init(
            DolbyVisionExtractorOutput(
                delegate = extractorOutput,
                config = config,
                nalFormat = nalFormat,
                stripDvRpu = stripDvRpu,
                stripHdr10PlusSei = stripHdr10PlusSei,
                vs10LiveConfig = vs10LiveConfig
            )
        )
    }

    @Throws(IOException::class)
    override fun read(extractorInput: ExtractorInput): Boolean = delegate.read(extractorInput)

    override fun isPackedAudioExtractor(): Boolean = delegate.isPackedAudioExtractor

    override fun isReusable(): Boolean = delegate.isReusable

    override fun recreate(): HlsMediaChunkExtractor = DolbyVisionHlsMediaChunkExtractor(
        delegate = delegate.recreate(),
        config = config,
        nalFormat = nalFormat,
        stripDvRpu = stripDvRpu,
        stripHdr10PlusSei = stripHdr10PlusSei,
        vs10LiveConfig = vs10LiveConfig
    )

    override fun onTruncatedSegmentParsed() = delegate.onTruncatedSegmentParsed()
}

/** How HEVC NAL units are framed in the sample stream for a given container. */
internal enum class NalFormat { ANNEX_B, LENGTH_DELIMITED }

/** 00 00 01 alone can't decide it: it is also the length prefix of a 256-511 byte NAL. */
internal fun hasFourByteStartCode(sample: ByteArray, length: Int): Boolean =
    length >= 4 && sample[0].toInt() == 0 && sample[1].toInt() == 0 && sample[2].toInt() == 0 && sample[3].toInt() == 1

/**
 * Per-playback DV7 to 8.1 conversion diagnostics, fed by the factory/transformer and read
 * by the player diagnostics. Reset per playback alongside the DoviBridge counters.
 */
internal object DolbyVisionConversionStats {
    const val LIVE_DM_WRITER_EXTRACTOR = 0
    const val LIVE_DM_WRITER_RENDERER = 1
    @Volatile var session = DolbyVisionStatsSession(); private set
    fun reset() { session = DolbyVisionStatsSession() }
    fun getCodecStringRewriteCount() = session.getCodecStringRewriteCount()
    fun getRpuDropCount() = session.getRpuDropCount()
    fun getLastSourceProfile() = session.getLastSourceProfile()
    fun getLastSelectedConversionMode() = session.getLastSelectedConversionMode()
    fun getLastElType() = session.getLastElType()
    fun getLastRpuMetadata() = session.getLastRpuMetadata()
    fun getFirstDm() = session.getFirstDm()
    fun liveDmAt(positionUs: Long) = session.liveDmAt(positionUs)
    fun getVs10Status() = session.getVs10Status()
}

internal class DolbyVisionStatsSession {
    private val codecStringRewriteCount = AtomicLong(0)
    // RPUs dropped because conversion failed (never forwarded raw).
    private val rpuDropCount = AtomicLong(0)
    @Volatile private var lastSourceProfile: Int? = null
    @Volatile private var lastConversionMode: Int? = null
    // EL type of the current stream (DoviBridge.EL_TYPE_* / -1 / -2).
    @Volatile private var lastElType: Int? = null
    // Static HDR metadata read from the current stream's first RPU.
    @Volatile private var lastRpuMetadata: DoviBridge.RpuStaticMetadata? = null
    // Live VS10 RPU injection / rewrite status for HUD diagnostics.
    @Volatile private var vs10Status: String? = null

    // HUD: RPU display-management summaries keyed by media time (us). The feeders (extractor hooks,
    // native FEL renderer) run seconds ahead of playback, so the HUD shows the entry at the playback position.
    // Writers: the extractor hooks (loader thread, tens of seconds ahead) and the native FEL renderer (playback
    // thread, <= 2.5 s ahead) can both run for one stream (e.g. HDR10+ SEI stripping in Native FEL mode), so each
    // keeps its own sampling throttle; a shared one would make every sample of both look due.
    val LIVE_DM_WRITER_EXTRACTOR = 0
    val LIVE_DM_WRITER_RENDERER = 1
    private val liveDm = java.util.TreeMap<Long, DoviBridge.RpuDmInfo>()
    private val liveDmLastSampledUs = java.util.concurrent.atomic.AtomicLongArray(2)
    private val liveDmInserts = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var firstDm: DoviBridge.RpuDmInfo? = null

    init {
        resetLiveDmThrottle()
    }

    private fun resetLiveDmThrottle() {
        for (i in 0 until liveDmLastSampledUs.length()) liveDmLastSampledUs.set(i, Long.MIN_VALUE)
    }

    @Synchronized fun reset() {
        codecStringRewriteCount.set(0)
        rpuDropCount.set(0)
        lastSourceProfile = null
        lastConversionMode = null
        lastElType = null
        lastRpuMetadata = null
        vs10Status = null
        liveDmInserts.set(0)
        liveDm.clear()
        resetLiveDmThrottle()
        firstDm = null
    }

    /**
     * True when the sample at [mediaTimeUs] should be parsed for the live HUD rows by [writer]: every
     * [LIVE_DM_INTERVAL_US] of media, and after a backward jump (seek). Samples arrive in decode order, so PTS
     * step back by a few frames all the time; only a step back of more than [LIVE_DM_BACK_JUMP_US] is a seek.
     */
    @Synchronized fun shouldSampleLiveDm(writer: Int, mediaTimeUs: Long): Boolean {
        val last = liveDmLastSampledUs.get(writer)
        return last == Long.MIN_VALUE || mediaTimeUs - last >= LIVE_DM_INTERVAL_US ||
            mediaTimeUs < last - LIVE_DM_BACK_JUMP_US
    }

    @Synchronized fun recordLiveDm(writer: Int, mediaTimeUs: Long, info: DoviBridge.RpuDmInfo?) {
        val previousUs = liveDmLastSampledUs.get(writer)
        if (previousUs != Long.MIN_VALUE && mediaTimeUs < previousUs - LIVE_DM_BACK_JUMP_US) {
            // A full future window must not evict every new entry after a backward seek.
            // Small decode-order PTS reversals do not invalidate the presentation cache.
            liveDm.clear()
            resetLiveDmThrottle()
        }
        liveDmLastSampledUs.set(writer, mediaTimeUs)
        if (info == null) return
        val first = firstDm
        // Stream-constant facts: prefer a summary whose RPU carried sequence info (bit depths, EL resampling).
        if (first == null || (first.blBitDepth == null && info.blBitDepth != null)) firstDm = info
        liveDm[mediaTimeUs] = info
        // Strict cap under the session lock, including during concurrent loader/renderer writes.
        while (liveDm.size > LIVE_DM_MAX_ENTRIES) liveDm.pollFirstEntry()
    }

    /** First RPU summary of this playback (stream-constant facts: CM version, levels, bit depths). */
    @Synchronized fun getFirstDm(): DoviBridge.RpuDmInfo? = firstDm

    /** The summary sampled at or just before [positionUs] (within [LIVE_DM_MAX_AGE_US]); prunes older entries. */
    @Synchronized fun liveDmAt(positionUs: Long): DoviBridge.RpuDmInfo? {
        val entry = liveDm.floorEntry(positionUs) ?: return null
        liveDm.headMap(positionUs - LIVE_DM_KEEP_BEHIND_US).clear()
        return entry.value.takeIf { positionUs - entry.key <= LIVE_DM_MAX_AGE_US }
    }

    private val LIVE_DM_INTERVAL_US = 500_000L
    private val LIVE_DM_BACK_JUMP_US = 1_000_000L
    private val LIVE_DM_MAX_AGE_US = 2_000_000L
    private val LIVE_DM_KEEP_BEHIND_US = 30_000_000L
    private val LIVE_DM_MAX_ENTRIES = 4096

    @Synchronized fun recordElType(code: Int) {
        lastElType = code
    }

    @Synchronized fun getLastElType(): Int? = lastElType

    @Synchronized fun recordRpuMetadata(metadata: DoviBridge.RpuStaticMetadata?) {
        if (metadata != null) lastRpuMetadata = metadata
    }

    @Synchronized fun getLastRpuMetadata(): DoviBridge.RpuStaticMetadata? = lastRpuMetadata

    @Synchronized fun recordRpuDrop() {
        rpuDropCount.incrementAndGet()
    }

    @Synchronized fun getRpuDropCount(): Long = rpuDropCount.get()

    /** Records the SOURCE DV profile (pre-conversion), e.g. 7. */
    @Synchronized fun recordSourceProfile(profile: Int?) {
        if (profile != null) lastSourceProfile = profile
    }

    @Synchronized fun recordConversionMode(mode: Int) {
        lastConversionMode = mode
    }

    @Synchronized fun recordCodecStringRewrite() {
        codecStringRewriteCount.incrementAndGet()
    }

    fun recordVs10Status(status: String) {
        vs10Status = status
    }

    fun getVs10Status(): String? = vs10Status

    @Synchronized fun getCodecStringRewriteCount(): Long = codecStringRewriteCount.get()
    @Synchronized fun getLastSourceProfile(): Int? = lastSourceProfile
    @Synchronized fun getLastSelectedConversionMode(): Int? = lastConversionMode
}

/**
 * Drives the per-stream conversion decision. Mirrors the auto-pick used by the
 * extractor hook installer: profile-7 AUTO = mode 1 (ToMel); profile-7 manual
 * Convert-to-DV8.1, or AUTO with [autoMode2], = mode 2; profile 5 = mode 2; a
 * [forcedMode] in 0..4 overrides all of it.
 */
internal data class DolbyVisionConversionConfig(
    val active: Boolean,
    val forcedMode: Int = -1,
    val dv5Enabled: Boolean = false,
    /** True when the user explicitly chose "Convert to DV8.1" (not AUTO). */
    val manualDv81: Boolean = false,
    val nativeProfile7: Boolean = false,
    /** AUTO converting profile 7 the way manual Convert to DV8.1 does (mode 2, fallback to 1). */
    val autoMode2: Boolean = false,
    /** The box has a Profile 5 Dolby Vision decoder: MKV HEVC tracks whose first RPU says Profile 5 are relabelled. */
    val relabelUnlabelledP5: Boolean = false,
    val stats: DolbyVisionStatsSession = DolbyVisionConversionStats.session
) {
    /** Mode-2 default with per-RPU fallback to mode 1 (not for a forced mode). */
    val allowMode2Fallback: Boolean get() = (manualDv81 || autoMode2) && forcedMode !in 0..4

    /**
     * A DV5 libdovi RPU rewrite runs only when a mode is forced in Advanced, OR when the user
     * explicitly chose Convert to DV8.1 with DV5 enabled. DV7 always converts.
     */
    val convertDv5Rpu: Boolean get() = forcedMode in 0..4 || (dv5Enabled && manualDv81)

    /** True when a track of [profile] should be converted. */
    fun shouldConvert(profile: Int?): Boolean {
        if (!active) return false
        return when (profile) {
            7 -> !nativeProfile7
            // DV5 is already single-layer; only convert it when the user explicitly chose
            // Convert to DV8.1. AUTO leaves DV5 alone (converting it breaks colors).
            5 -> dv5Enabled && manualDv81
            else -> false
        }
    }

    /**
     * libdovi conversion mode to use for [profile].
     *
     * In libdovi 3.3.2 the C API maps 0 -> Lossless, 1 -> ToMel, 2 and 3 ->
     * To81, 4 -> To84, anything else -> Lossless; the header's per-mode
     * comment disagrees with the code. P5 uses mode 2, the value where both
     * agree. To81MappingPreserved is not reachable through the C API and is
     * never requested: it keeps composer curves that assume the enhancement
     * layer this pipeline strips.
     */
    fun conversionMode(profile: Int?): Int {
        if (forcedMode in 0..4) return forcedMode
        return when {
            profile == 5 -> 2
            manualDv81 || autoMode2 -> 2 // prefers mode 2 (falls back to 1)
            else -> 1       // AUTO convert stays on mode 1
        }
    }
}

// Fixed HDR10 (BT.2020 / limited-range / PQ) colour signalling. Applied to
// the stripped base layer's Format so the Android display framework switches the
// sink into HDR mode. The stripped stream is genuine HDR10 in-band (the SPS VUI
// is preserved by the strip), but Format.colorInfo is usually null on DV
// containers, and some sinks (e.g. Amlogic AM9 Pro) act on the framework's
// colorInfo, not the in-band SPS - leaving the display in SDR (PQ shown as SDR
// reads as a purple tint) until this is set.
@UnstableApi
private fun hdr10ColorInfo(hdrStaticInfo: ByteArray? = null): ColorInfo = ColorInfo.Builder()
    .setColorSpace(C.COLOR_SPACE_BT2020)
    .setColorRange(C.COLOR_RANGE_LIMITED)
    .setColorTransfer(C.COLOR_TRANSFER_ST2084)
    .apply { if (hdrStaticInfo != null) setHdrStaticInfo(hdrStaticInfo) }
    .build()

/** DV profile from a codec string (dvhe/dvav/dvh1/dva1.NN.*), or null. */
private fun dvProfileOf(codecs: String?): Int? {
    if (codecs.isNullOrBlank()) return null
    val m = Regex("^(?:dvhe|dvav|dvh1|dva1)\\.(\\d+)\\.").find(codecs.trim().lowercase()) ?: return null
    return m.groupValues[1].toIntOrNull()
}

/**
 * Wraps the vendored MKV extractor on the strip path to add HDR10
 * colorInfo to the video Format. The MKV path rewrites samples via the
 * transformer but never touches the Format, so - unlike the native path's
 * NativeOptimizedVideoTrackOutput.format() - it needs this thin output wrapper.
 * P7/P8.1 only; leaves an already-HDR (ST2084) Format untouched.
 */
@UnstableApi
internal class HdrColorSignalingExtractor(
    internal val delegate: Extractor
) : Extractor {
    override fun init(output: ExtractorOutput) =
        delegate.init(HdrColorSignalingExtractorOutput(output))

    @Throws(IOException::class)
    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    @Throws(IOException::class)
    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
        delegate.read(input, seekPosition)

    override fun seek(position: Long, timeUs: Long) = delegate.seek(position, timeUs)
    override fun release() = delegate.release()
    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}

@UnstableApi
private class HdrColorSignalingExtractorOutput(
    private val delegate: ExtractorOutput
) : ExtractorOutput {
    override fun track(id: Int, type: Int): TrackOutput {
        val track = delegate.track(id, type)
        return if (type == C.TRACK_TYPE_VIDEO) HdrColorSignalingTrackOutput(track) else track
    }

    override fun endTracks() = delegate.endTracks()
    override fun seekMap(seekMap: SeekMap) = delegate.seekMap(seekMap)
}

@UnstableApi
private class HdrColorSignalingTrackOutput(
    private val delegate: TrackOutput
) : TrackOutput by delegate {
    override fun format(format: Format) {
        if (format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE) {
            delegate.format(format)
            return
        }
        val profile = dvProfileOf(format.codecs)
        val out = if ((profile == 7 || profile == 8) &&
            format.colorInfo?.colorTransfer != C.COLOR_TRANSFER_ST2084 &&
            format.colorInfo?.colorTransfer != C.COLOR_TRANSFER_HLG
        ) {
            format.buildUpon().setColorInfo(hdr10ColorInfo()).build()
        } else {
            format
        }
        delegate.format(out)
    }
}

/** Wraps an [Extractor] to inject a DV-rewriting [ExtractorOutput]. */
@UnstableApi
private class DolbyVisionExtractor(
    private val delegate: Extractor,
    private val config: DolbyVisionConversionConfig,
    private val nalFormat: NalFormat,
    private val stripDvRpu: Boolean = false,
    private val stripHdr10PlusSei: Boolean = false,
    private val vs10LiveConfig: Vs10LiveConfig
) : Extractor {

    override fun init(output: ExtractorOutput) {
        delegate.init(
            DolbyVisionExtractorOutput(
                delegate = output,
                config = config,
                nalFormat = nalFormat,
                stripDvRpu = stripDvRpu,
                stripHdr10PlusSei = stripHdr10PlusSei,
                vs10LiveConfig = vs10LiveConfig
            )
        )
    }

    @Throws(IOException::class)
    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    @Throws(IOException::class)
    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
        delegate.read(input, seekPosition)

    override fun seek(position: Long, timeUs: Long) = delegate.seek(position, timeUs)

    override fun release() = delegate.release()

    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}

/** Wraps an [ExtractorOutput] to swap video [TrackOutput]s for DV-rewriting ones. */
@UnstableApi
private class DolbyVisionExtractorOutput(
    private val delegate: ExtractorOutput,
    private val config: DolbyVisionConversionConfig,
    private val nalFormat: NalFormat,
    private val stripDvRpu: Boolean = false,
    private val stripHdr10PlusSei: Boolean = false,
    private val vs10LiveConfig: Vs10LiveConfig
) : ExtractorOutput {

    override fun track(id: Int, type: Int): TrackOutput {
        val track = delegate.track(id, type)
        return if (type == C.TRACK_TYPE_VIDEO) {
            NativeOptimizedVideoTrackOutput(
                delegate = track,
                config = config,
                nalFormat = nalFormat,
                stripDvRpu = stripDvRpu,
                stripHdr10PlusSei = stripHdr10PlusSei,
                vs10LiveConfig = vs10LiveConfig
            )
        } else {
            track
        }
    }

    override fun endTracks() = delegate.endTracks()

    override fun seekMap(seekMap: SeekMap) = delegate.seekMap(seekMap)
}

@UnstableApi
private class NativeOptimizedVideoTrackOutput(
    private val delegate: TrackOutput,
    private val config: DolbyVisionConversionConfig,
    private val nalFormat: NalFormat,
    private val stripDvRpu: Boolean = false,
    private val stripHdr10PlusSei: Boolean = false,
    private val vs10LiveConfig: Vs10LiveConfig
) : TrackOutput {

    private var pendingBuf = ByteArray(0)
    private var pendingLen = 0
    private var inputScratch = ByteArray(0)
    private var rpuAppendBuf = ByteArray(0)
    private val vs10RewriteScratch = ExposedByteArrayOutputStream(64 * 1024)
    private val hdr10PlusStripScratch = ExposedByteArrayOutputStream(64 * 1024)
    private val scratch = ParsableByteArray()

    private var converting = false
    private var shouldProcess = false
    private var injectingHdr10ToDv81 = false
    private var rewritingNativeDvVs10 = false
    private var hdr10ToDv81RpuNal: ByteArray? = null
    private var currentHdrStaticInfo: ByteArray? = null
    private var staticSeiProbeComplete = false
    private var staticSeiProbeAttempts = 0
    private val hdr10StaticRpuCache = Hdr10StaticVs10RpuCache(vs10LiveConfig)
    private val hdr10PlusSmoother = Hdr10PlusVs10RpuSmoother(liveConfig = vs10LiveConfig)
    private var loggedDynamicHdr10Plus = false
    private var profile: Int? = null
    private var codecs: String? = null
    private var nalLengthFieldLength = 4
    // Once-per-stream RPU static-metadata probe state (diagnostics only).
    private var metadataProbed = false
    private var metadataProbeAttempts = 0

    private fun ensurePendingCapacity(extra: Int) {
        val need = pendingLen + extra
        if (pendingBuf.size < need) {
            var newSize = if (pendingBuf.isEmpty()) 16 * 1024 else pendingBuf.size
            while (newSize < need) newSize = newSize shl 1
            pendingBuf = pendingBuf.copyOf(newSize)
        }
    }

    private fun ensureInputScratch(size: Int) {
        if (inputScratch.size < size) {
            var newSize = if (inputScratch.isEmpty()) 16 * 1024 else inputScratch.size
            while (newSize < size) newSize = newSize shl 1
            inputScratch = ByteArray(newSize)
        }
    }

    override fun durationUs(durationUs: Long) = delegate.durationUs(durationUs)

    override fun format(format: Format) {
        if (format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE) {
            shouldProcess = false
            converting = false
            injectingHdr10ToDv81 = false
            rewritingNativeDvVs10 = false
            hdr10ToDv81RpuNal = null
            pendingLen = 0
            delegate.format(format)
            return
        }
        profile = parseDvProfile(format.codecs)
        converting = config.active && config.shouldConvert(profile)
        injectingHdr10ToDv81 = false
        rewritingNativeDvVs10 = false
        hdr10ToDv81RpuNal = null
        val staticInfoCopy = format.colorInfo?.hdrStaticInfo?.copyOf()
        currentHdrStaticInfo = staticInfoCopy
        staticSeiProbeComplete = Hdr10StaticSeiParser.hasCompleteMetadata(staticInfoCopy)
        staticSeiProbeAttempts = 0
        hdr10PlusSmoother.reset(staticInfoCopy)
        loggedDynamicHdr10Plus = false
        nalLengthFieldLength = parseNalLengthFieldLength(format)
        // The SOURCE profile for the HUD / diagnostics (the codecs rewrite below says 8 for converted P7;
        // the MKV path records it in its transformer).
        if (profile != null) config.stats.recordSourceProfile(profile)

        val strippedCodecs = if (stripDvRpu) stripDvCodecString(format.codecs) else null
        val codecsToUse = strippedCodecs ?: if (converting) rewriteDvCodecString(format.codecs) else format.codecs

        var outFormat = format
        if (codecsToUse != null && codecsToUse != format.codecs) {
            outFormat = format.buildUpon().setCodecs(codecsToUse).build()
        }
        if (stripDvRpu && strippedCodecs != null) {
            outFormat = outFormat.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).build()
            // The stripped base layer is HDR10, but the container/DV Format
            // rarely carries colorInfo, so on some sinks (e.g. Amlogic AM9 Pro)
            // the Android display framework never learns the content is HDR and
            // leaves the display in SDR - PQ shown as SDR reads as a purple tint.
            // Populate colorInfo so the framework drives the HDR mode switch.
            // P7/P8.1 only (P5's base is IPT-PQ, not BT.2020).
            if ((profile == 7 || profile == 8) &&
                outFormat.colorInfo?.colorTransfer != C.COLOR_TRANSFER_ST2084 &&
                outFormat.colorInfo?.colorTransfer != C.COLOR_TRANSFER_HLG
            ) {
                outFormat = outFormat.buildUpon().setColorInfo(hdr10ColorInfo()).build()
            }
        }

        val rewriteSamples = converting && !(profile == 5 && !config.convertDv5Rpu)
        val shouldStripDovi = stripDvRpu && strippedCodecs != null && strippedCodecs != format.codecs

        val vs10Snap = vs10LiveConfig.current
        val detectedColorTransfer = if (format.sampleMimeType == MimeTypes.VIDEO_H265) {
            PlaybackVideoColorTransfer.of(format)
        } else {
            format.colorInfo?.colorTransfer ?: Format.NO_VALUE
        }
        val effectiveColorTransfer = if (
            detectedColorTransfer == Format.NO_VALUE &&
            staticInfoCopy != null &&
            staticInfoCopy.size >= 25 &&
            format.colorInfo?.colorSpace == C.COLOR_SPACE_BT2020
        ) {
            C.COLOR_TRANSFER_ST2084
        } else {
            detectedColorTransfer
        }
        if (vs10Snap.hdr10OrPlusActive &&
            !stripDvRpu &&
            profile == null &&
            format.sampleMimeType == MimeTypes.VIDEO_H265 &&
            effectiveColorTransfer == C.COLOR_TRANSFER_ST2084
        ) {
            val initialTrim = if (vs10Snap.applyHdr10) {
                vs10Snap.trim
            } else {
                Hdr10ToDv81RpuGenerator.Vs10TrimParams.NEUTRAL_1_TO_1
            }
            val nal = Hdr10ToDv81RpuGenerator.buildAndValidateProfile81Nal(
                hdrStaticInfo = staticInfoCopy,
                trim = initialTrim,
                label = "${vs10Snap.preset.name}, peak=${vs10Snap.trim.targetPeakNits}nits"
            )
            if (nal != null) {
                hdr10ToDv81RpuNal = nal
                hdr10StaticRpuCache.reset(staticInfoCopy, nal)
                injectingHdr10ToDv81 = true
                config.stats.recordVs10Status("HDR10 → DV 8.1")
                val outBuilder = outFormat.buildUpon()
                    .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
                    .setCodecs(Hdr10ToDv81RpuGenerator.DV81_CODEC_STRING)
                if (outFormat.colorInfo?.colorTransfer != C.COLOR_TRANSFER_ST2084) {
                    outBuilder.setColorInfo(hdr10ColorInfo(staticInfoCopy))
                }
                outFormat = outBuilder.build()
                android.util.Log.i(
                    "AioVs10Rpu",
                    "AIO_VS10: $nalFormat HDR10->DV8.1 active (rpu=${nal.size}B, preset=${vs10Snap.preset.name}, peak=${vs10Snap.trim.targetPeakNits}nits)"
                )
            } else {
                config.stats.recordVs10Status("RPU rejected")
            }
        } else if (vs10Snap.nativeDvActive &&
            !stripDvRpu &&
            profile != null &&
            carriesHevc(format)
        ) {
            rewritingNativeDvVs10 = true
            config.stats.recordVs10Status("Native DV P$profile L2")
            android.util.Log.i(
                "AioVs10Rpu",
                "AIO_VS10: $nalFormat native DV P$profile L2 trim active (preset=${vs10Snap.preset.name}, peak=${vs10Snap.trim.targetPeakNits}nits)"
            )
        }

        shouldProcess = carriesHevc(format) &&
            (rewriteSamples || shouldStripDovi || stripHdr10PlusSei || injectingHdr10ToDv81 || rewritingNativeDvVs10)
        codecs = outFormat.codecs
        delegate.format(outFormat)
    }

    @Throws(IOException::class)
    override fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int
    ): Int {
        if (!shouldProcess) return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
        ensureInputScratch(length)
        val read = input.read(inputScratch, 0, length)
        if (read == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw EOFException()
        }
        if (read <= 0) return read
        if (sampleDataPart == TrackOutput.SAMPLE_DATA_PART_MAIN) {
            ensurePendingCapacity(read)
            System.arraycopy(inputScratch, 0, pendingBuf, pendingLen, read)
            pendingLen += read
        } else {
            scratch.reset(inputScratch, read)
            delegate.sampleData(scratch, read, sampleDataPart)
        }
        return read
    }

    override fun sampleData(
        data: ParsableByteArray,
        length: Int,
        sampleDataPart: Int
    ) {
        if (!shouldProcess || sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN || length <= 0) {
            delegate.sampleData(data, length, sampleDataPart)
            return
        }
        ensurePendingCapacity(length)
        data.readBytes(pendingBuf, pendingLen, length)
        pendingLen += length
    }

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: TrackOutput.CryptoData?
    ) {
        if (!shouldProcess || pendingLen == 0) {
            delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            return
        }

        if (cryptoData != null || flags and C.BUFFER_FLAG_ENCRYPTED != 0) {
            throw IOException("Protected sample cannot enter the Dolby Vision transform path")
        }
        // Read the RPU's static HDR metadata once per stream for
        // Diagnostics. Covers MP4/fMP4/TS on both the convert and strip paths
        // (both reach here with shouldProcess). Best-effort and read-only: it
        // never alters the sample or the output below.
        if (!metadataProbed && metadataProbeAttempts < METADATA_PROBE_ATTEMPT_LIMIT &&
            DoviBridge.isAvailable()
        ) {
            metadataProbeAttempts++
            // The extractor's declared nalFormat is not reliable for the bytes
            // that actually reach this track output: an Mp4Extractor stream can
            // arrive Annex-B (a leading 00 00 (00) 01 start code) rather than
            // length-delimited, so detect the framing from the sample itself.
            val annexB = pendingLen >= 4 &&
                pendingBuf[0].toInt() == 0 && pendingBuf[1].toInt() == 0 &&
                (pendingBuf[2].toInt() == 1 ||
                    (pendingBuf[2].toInt() == 0 && pendingBuf[3].toInt() == 1))
            if (metadataProbeAttempts == 1) {
                val diag = if (annexB) "framing=annexB" else
                    "framing=LD nlf=$nalLengthFieldLength nalTypes=" +
                        HevcDvRpuStripper.listNalTypesLengthDelimited(pendingBuf, pendingLen, nalLengthFieldLength)
                android.util.Log.i(
                    "DVMetaProbe",
                    "hookB entered fmt=$nalFormat pendingLen=$pendingLen $diag"
                )
            }
            val rpu = if (annexB) {
                HevcDvRpuStripper.findRpuNalAnnexB(pendingBuf, pendingLen)
            } else {
                HevcDvRpuStripper.findRpuNalLengthDelimited(pendingBuf, pendingLen, nalLengthFieldLength)
            }
            if (rpu != null) {
                metadataProbed = true
                val meta = DoviBridge.getRpuStaticMetadata(pendingBuf, rpu.first, rpu.second)
                config.stats.recordRpuMetadata(meta)
                // FEL/MEL for the HUD's "Profile 7.x FEL/MEL -> 8.1" (the MKV transformer probes its own).
                if (profile == 7) {
                    config.stats.recordElType(
                        DoviBridge.detectRpuElType(pendingBuf, rpu.first, rpu.second)
                    )
                }
                android.util.Log.i(
                    "DVMetaProbe",
                    "hookB fmt=$nalFormat rpuLen=${rpu.second} meta=${meta?.toDiagnosticLine() ?: "null"}"
                )
            }
        }

        // HUD: live RPU display-management summary (L1 scene light, L5 active area, ...), read from
        // the source RPU before any conversion, every ~0.5 s of media. Read-only.
        val liveWriter = config.stats.LIVE_DM_WRITER_EXTRACTOR
        if (DoviBridge.isAvailable() && config.stats.shouldSampleLiveDm(liveWriter, timeUs)) {
            // Only this access unit: the last `offset` bytes already belong to the next one.
            val auLen = pendingLen - offset.coerceIn(0, pendingLen)
            val annexB = auLen >= 4 &&
                pendingBuf[0].toInt() == 0 && pendingBuf[1].toInt() == 0 &&
                (pendingBuf[2].toInt() == 1 ||
                    (pendingBuf[2].toInt() == 0 && pendingBuf[3].toInt() == 1))
            val rpu = if (annexB) {
                HevcDvRpuStripper.findRpuNalAnnexB(pendingBuf, auLen)
            } else {
                HevcDvRpuStripper.findRpuNalLengthDelimited(pendingBuf, auLen, nalLengthFieldLength)
            }
            config.stats.recordLiveDm(
                liveWriter,
                timeUs,
                rpu?.let { DoviBridge.getRpuDmInfo(pendingBuf, it.first, it.second) }
            )
        }

        val carrySize = offset.coerceIn(0, pendingLen)
        val sampleEnd = pendingLen - carrySize

        val mode = if (converting) config.conversionMode(profile) else 1
        // Same reason as the probe above: Mp4Extractor hands over start codes, not length prefixes.
        val isAnnexB = nalFormat == NalFormat.ANNEX_B || hasFourByteStartCode(pendingBuf, sampleEnd)
        val formatVal = if (isAnnexB) 0 else 1

        val syntheticRpu = if (injectingHdr10ToDv81) hdr10ToDv81RpuNal else null
        val outputData: ByteArray
        val outputLen: Int

        if (syntheticRpu != null) {
            if (!staticSeiProbeComplete && staticSeiProbeAttempts < STATIC_SEI_PROBE_LIMIT) {
                staticSeiProbeAttempts++
                val seiMeta = if (isAnnexB) {
                    Hdr10StaticSeiParser.extractAnnexB(pendingBuf, sampleEnd)
                } else {
                    Hdr10StaticSeiParser.extractLengthDelimited(pendingBuf, sampleEnd, nalLengthFieldLength)
                }
                if (seiMeta != null) {
                    val merged = Hdr10StaticSeiParser.mergeIntoCta861StaticInfo(currentHdrStaticInfo, seiMeta)
                    if (merged != null) {
                        currentHdrStaticInfo = merged
                        hdr10StaticRpuCache.updateStaticInfo(merged)
                        hdr10PlusSmoother.updateStaticInfo(merged)
                        if (!loggedDynamicHdr10Plus) {
                            val tag = Hdr10StaticSeiParser.formatDiagnosticTag(merged)
                            config.stats.recordVs10Status(
                                if (tag != null) "HDR10 → DV 8.1 ($tag)" else "HDR10 → DV 8.1"
                            )
                        }
                        android.util.Log.i(
                            "AioVs10Rpu",
                            "AIO_VS10: $nalFormat in-band SEI metadata detected (master=${seiMeta.maxMasteringNits}n, cll=${seiMeta.maxCll}, fall=${seiMeta.maxFall})"
                        )
                    }
                    if (Hdr10StaticSeiParser.hasCompleteMetadata(currentHdrStaticInfo)) {
                        staticSeiProbeComplete = true
                    }
                }
            }
            val dynLum = if (isAnnexB) {
                Hdr10PlusSeiParser.extractAnnexB(pendingBuf, sampleEnd)
            } else {
                Hdr10PlusSeiParser.extractLengthDelimited(pendingBuf, sampleEnd, nalLengthFieldLength)
            }
            val rpuToAppend = if (dynLum != null) {
                if (!loggedDynamicHdr10Plus) {
                    loggedDynamicHdr10Plus = true
                    config.stats.recordVs10Status("HDR10+ → DV 8.1")
                    android.util.Log.i(
                        "AioVs10Rpu",
                        "AIO_VS10: $nalFormat dynamic HDR10+ -> DV8.1 L1 active (peak=${dynLum.peakNits} avg=${dynLum.avgNits})"
                    )
                }
                hdr10PlusSmoother.resolve(dynLum, timeUs, syntheticRpu)
            } else {
                hdr10StaticRpuCache.resolve(syntheticRpu)
            }

            // Strip conflicting HDR10+ SEI when dynamic HDR10+ is converted or stripHdr10PlusSei is enabled
            val strippedHdr10Plus = if (dynLum != null || stripHdr10PlusSei) {
                if (isAnnexB) {
                    HevcHdr10PlusStripper.stripHdr10PlusAnnexB(pendingBuf, sampleEnd, hdr10PlusStripScratch)
                } else {
                    HevcHdr10PlusStripper.stripHdr10PlusLengthDelimited(
                        pendingBuf, sampleEnd, nalLengthFieldLength, hdr10PlusStripScratch
                    )
                }
            } else {
                false
            }
            val baseBuf = if (strippedHdr10Plus) hdr10PlusStripScratch.backingArray() else pendingBuf
            val baseLen = if (strippedHdr10Plus) hdr10PlusStripScratch.size() else sampleEnd
            val alreadyHasRpu = if (isAnnexB) {
                Hdr10ToDv81RpuGenerator.hasUnSpec62AnnexB(baseBuf, baseLen)
            } else {
                Hdr10ToDv81RpuGenerator.hasUnSpec62LengthDelimited(baseBuf, baseLen, nalLengthFieldLength)
            }
            if (!alreadyHasRpu && (isAnnexB || nalLengthFieldLength in 1..4)) {
                val prefixLen = if (isAnnexB) 4 else nalLengthFieldLength
                val totalLen = baseLen + prefixLen + rpuToAppend.size
                if (rpuAppendBuf.size < totalLen) {
                    var newSize = if (rpuAppendBuf.isEmpty()) 32 * 1024 else rpuAppendBuf.size
                    while (newSize < totalLen) newSize = newSize shl 1
                    rpuAppendBuf = ByteArray(newSize)
                }
                System.arraycopy(baseBuf, 0, rpuAppendBuf, 0, baseLen)
                if (isAnnexB) {
                    rpuAppendBuf[baseLen] = 0
                    rpuAppendBuf[baseLen + 1] = 0
                    rpuAppendBuf[baseLen + 2] = 0
                    rpuAppendBuf[baseLen + 3] = 1
                } else {
                    val nalSize = rpuToAppend.size
                    for (i in 0 until nalLengthFieldLength) {
                        val shift = (nalLengthFieldLength - 1 - i) * 8
                        rpuAppendBuf[baseLen + i] = ((nalSize ushr shift) and 0xFF).toByte()
                    }
                }
                System.arraycopy(rpuToAppend, 0, rpuAppendBuf, baseLen + prefixLen, rpuToAppend.size)
                outputData = rpuAppendBuf
                outputLen = totalLen
            } else {
                outputData = baseBuf
                outputLen = baseLen
            }
        } else {
            // Process in native C++ layer when converting/stripping
            val needsNativePass = converting || stripDvRpu || stripHdr10PlusSei
            val written = if (needsNativePass) {
                DoviBridge.processVideoSampleNonAllocating(
                    sample = pendingBuf,
                    sampleLen = sampleEnd,
                    nalFormat = formatVal,
                    nalLengthFieldLength = nalLengthFieldLength,
                    convertDovi = converting,
                    doviMode = mode,
                    doviProfile = profile ?: -1,
                    stripDoviRpu = stripDvRpu,
                    stripHdr10Plus = stripHdr10PlusSei
                )
            } else {
                0
            }

            val useRewritten = written > 0
            val midData = if (useRewritten) DoviBridge.rpuOutBuffer else pendingBuf
            val midLen = if (useRewritten) written else sampleEnd

            if (rewritingNativeDvVs10) {
                val liveTrim = vs10LiveConfig.current.trim
                val vs10Rewritten = if (isAnnexB) {
                    Hdr10ToDv81RpuGenerator.rewriteInBandRpuAnnexB(midData, midLen, liveTrim, vs10RewriteScratch)
                } else {
                    Hdr10ToDv81RpuGenerator.rewriteInBandRpuLengthDelimited(
                        midData, midLen, nalLengthFieldLength, liveTrim, vs10RewriteScratch
                    )
                }
                if (vs10Rewritten) {
                    outputData = vs10RewriteScratch.backingArray()
                    outputLen = vs10RewriteScratch.size()
                } else {
                    outputData = midData
                    outputLen = midLen
                }
            } else {
                outputData = midData
                outputLen = midLen
            }
        }

        scratch.reset(outputData, outputLen)
        delegate.sampleData(scratch, outputLen)
        delegate.sampleMetadata(timeUs, flags, outputLen, 0, cryptoData)

        if (carrySize > 0) {
            System.arraycopy(pendingBuf, sampleEnd, pendingBuf, 0, carrySize)
        }
        pendingLen = carrySize
    }

    private companion object {
        // Bound the diagnostics RPU probe so a mis-signalled stream that
        // never yields an RPU can't walk NALs on every sample indefinitely.
        const val METADATA_PROBE_ATTEMPT_LIMIT = 30
        const val STATIC_SEI_PROBE_LIMIT = 16

        fun parseDvProfile(codecs: String?): Int? {
            if (codecs.isNullOrBlank()) return null
            val m = Regex("^(?:dvhe|dvav|dvh1|dva1)\\.(\\d+)\\.")
                .find(codecs.trim().lowercase()) ?: return null
            return m.groupValues[1].toIntOrNull()
        }

        // The sample rewrite reads every NAL as HEVC.
        fun carriesHevc(format: Format): Boolean = when (format.sampleMimeType) {
            MimeTypes.VIDEO_H265 -> true
            MimeTypes.VIDEO_DOLBY_VISION ->
                Regex("^(?:dvhe|dvh1)\\.").containsMatchIn(format.codecs.orEmpty().trim().lowercase())
            else -> false
        }

        fun rewriteDvCodecString(codecs: String?): String? {
            if (codecs.isNullOrBlank()) return null
            return Regex("(?i)(dvhe|dvav|dvh1|dva1)\\.0[57]\\.")
                .replace(codecs) { mr -> "${mr.groupValues[1]}.08." }
        }

        fun stripDvCodecString(codecs: String?): String? {
            if (codecs.isNullOrBlank()) return null
            return Regex("(?i)(dvhe|dvh1)\\.[0-9]+\\.[0-9]+")
                .replace(codecs.trim()) { "hvc1.2.4.L153.B0" }
                .takeIf { it != codecs }
        }

        fun parseNalLengthFieldLength(format: Format): Int {
            val csd = format.initializationData.firstOrNull() ?: return 4
            if (csd.size <= 21) return 4
            if (csd[0].toInt() != 1) return 4
            return (csd[21].toInt() and 0x03) + 1
        }
    }
}
