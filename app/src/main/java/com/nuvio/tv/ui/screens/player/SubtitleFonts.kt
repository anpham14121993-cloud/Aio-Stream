package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import android.os.Build
import androidx.annotation.FontRes
import androidx.annotation.RequiresApi
import androidx.core.content.res.ResourcesCompat
import com.nuvio.tv.R
import com.nuvio.tv.core.player.ImportedSubtitleFontStore
import com.nuvio.tv.core.player.ImportedSubtitleFonts
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.domain.model.AppFont
import com.nuvio.tv.domain.model.SubtitleFont
import java.util.concurrent.ConcurrentHashMap

@FontRes
internal fun AppFont.fontResource(): Int = when (this) {
    AppFont.INTER -> R.font.inter_variable
    AppFont.DM_SANS -> R.font.dm_sans_variable
    AppFont.OPEN_SANS -> R.font.opensans_variable
    AppFont.ATKINSON_HYPERLEGIBLE_NEXT -> R.font.atkinson_hyperlegible_next_variable
    AppFont.SOURCE_SANS_3 -> R.font.source_sans3_variable
}

/** Regular (or, for Noto, semi-bold) file of the subtitle font; may be a variable font. */
@FontRes
internal fun SubtitleFont.fontResource(): Int = when (this) {
    SubtitleFont.ROBOTO -> R.font.subtitle_roboto_variable
    SubtitleFont.MONTSERRAT -> R.font.subtitle_montserrat_regular
    SubtitleFont.NOTO_SANS_SEMIBOLD -> R.font.subtitle_noto_sans_semibold
    SubtitleFont.ASAP_CONDENSED -> R.font.subtitle_asap_condensed_regular
    else -> requireNotNull(appFont).fontResource()
}

/** Separate bold file for static fonts; variable fonts take their bold from the weight axis. */
@FontRes
internal fun SubtitleFont.boldFontResource(): Int? = when (this) {
    SubtitleFont.MONTSERRAT -> R.font.subtitle_montserrat_bold
    SubtitleFont.NOTO_SANS_SEMIBOLD -> R.font.subtitle_noto_sans_bold
    SubtitleFont.ASAP_CONDENSED -> R.font.subtitle_asap_condensed_bold
    else -> null
}

internal fun SubtitleFont.regularWeight(): Int = if (this == SubtitleFont.NOTO_SANS_SEMIBOLD) 600 else 400

internal fun subtitleFontWeight(font: SubtitleFont?, bold: Boolean): Int =
    if (bold) 700 else font?.regularWeight() ?: 400

/** File and weight drawn for a choice; [weightFromFile] is false when the file is not already that weight. */
internal data class SubtitleFontFace(@param:FontRes val resource: Int, val weight: Int, val weightFromFile: Boolean)

internal fun SubtitleFont.face(bold: Boolean): SubtitleFontFace {
    val boldFile = boldFontResource()
    return when {
        bold && boldFile != null -> SubtitleFontFace(boldFile, 700, true)
        else -> SubtitleFontFace(fontResource(), subtitleFontWeight(this, bold), boldFile != null)
    }
}

/** Noto Sans semi-bold and bold for every script the app is translated into (CJK comes from the system). */
internal val NOTO_SUBTITLE_SCRIPT_FONTS: List<Pair<Int, Int>> = listOf(
    R.font.subtitle_noto_sans_arabic_semibold to R.font.subtitle_noto_sans_arabic_bold,
    R.font.subtitle_noto_sans_hebrew_semibold to R.font.subtitle_noto_sans_hebrew_bold,
    R.font.subtitle_noto_sans_devanagari_semibold to R.font.subtitle_noto_sans_devanagari_bold,
    R.font.subtitle_noto_sans_bengali_semibold to R.font.subtitle_noto_sans_bengali_bold,
    R.font.subtitle_noto_sans_tamil_semibold to R.font.subtitle_noto_sans_tamil_bold,
)

private val notoTypefaces = ConcurrentHashMap<Boolean, Typeface>()

/** The imported font when one is chosen and its file is here, else the bundled choice. */
internal fun resolvedSubtitleTypeface(context: Context, style: SubtitleStyleSettings): Typeface =
    importedSubtitleTypeface(context, style.importedFontId, style.bold)
        ?: subtitleTypeface(context, style.font, style.bold)

internal fun importedSubtitleTypeface(context: Context, id: String?, bold: Boolean): Typeface? {
    if (id == null || !ImportedSubtitleFonts.isImportedId(id)) return null
    val base = ImportedSubtitleFontStore.get(context).typeface(id) ?: return null
    return if (bold) Typeface.create(base, Typeface.BOLD) else base
}

/** Cached Android resources; never resolved from the UI font or downloaded. */
internal fun subtitleTypeface(context: Context?, font: SubtitleFont?, bold: Boolean): Typeface {
    if (font == null) return if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    val ctx = requireNotNull(context)
    if (font == SubtitleFont.NOTO_SANS_SEMIBOLD && Build.VERSION.SDK_INT >= 29) {
        runCatching { notoTypefaces.getOrPut(bold) { notoSubtitleTypeface(ctx, bold) } }.getOrNull()?.let { return it }
    }
    val face = font.face(bold)
    val base = ResourcesCompat.getFont(ctx, face.resource)
        ?: return if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    if (face.weightFromFile) {
        val asRegular = !bold && face.weight != NOTO_REGULAR_DRAWN_WEIGHT && Build.VERSION.SDK_INT >= 28
        return if (asRegular) Typeface.create(base, NOTO_REGULAR_DRAWN_WEIGHT, false) else base
    }
    return if (Build.VERSION.SDK_INT >= 28) Typeface.create(base, face.weight, false)
    else Typeface.create(base, if (bold) Typeface.BOLD else Typeface.NORMAL)
}

/**
 * Android treats a face of weight 600 or more as bold, so an italic span on Noto's semi-bold regular asked for bold
 * italic and drew the bold file. The semi-bold file is registered as the family's regular instead.
 */
internal const val NOTO_REGULAR_DRAWN_WEIGHT = 400

internal fun notoDrawnWeight(bold: Boolean): Int = if (bold) 700 else NOTO_REGULAR_DRAWN_WEIGHT

@RequiresApi(29)
private fun notoSubtitleTypeface(context: Context, bold: Boolean): Typeface {
    fun family(regular: Int, boldRes: Int) = FontFamily.Builder(
        Font.Builder(context.resources, regular).setWeight(notoDrawnWeight(false)).build()
    ).addFont(Font.Builder(context.resources, boldRes).setWeight(notoDrawnWeight(true)).build()).build()
    val builder = Typeface.CustomFallbackBuilder(family(R.font.subtitle_noto_sans_semibold, R.font.subtitle_noto_sans_bold))
    NOTO_SUBTITLE_SCRIPT_FONTS.forEach { (regular, boldRes) -> builder.addCustomFallback(family(regular, boldRes)) }
    return builder.setSystemFallback("sans-serif")
        .setStyle(FontStyle(notoDrawnWeight(bold), FontStyle.FONT_SLANT_UPRIGHT))
        .build()
}
