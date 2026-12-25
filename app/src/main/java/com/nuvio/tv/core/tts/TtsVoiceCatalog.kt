package com.nuvio.tv.core.tts

import android.content.Context

enum class SpeakerGender {
    MALE,
    FEMALE,
    UNSPECIFIED
}

enum class TtsBackendType {
    VIENEU_VPS,
    GOOGLE_TRANSLATE
}

data class TtsVoiceOption(
    val id: String,
    val displayName: String,
    val regionLabel: String,
    val gender: SpeakerGender,
    val backend: TtsBackendType,
    val remoteVoiceId: String? = null,
    val defaultSpeed: Float = 1.0f
)

/**
 * Catalog of available subtitle dubbing (TTS) voices.
 */
object TtsVoiceCatalog {
    const val GOOGLE_VOICE_ID = "google_online"
    const val DEFAULT_FEMALE_VOICE_ID = "vps_lac_phi_s2"
    const val DEFAULT_MALE_VOICE_ID = "vps_hai_dang"

    val voices: List<TtsVoiceOption> = listOf(
        // VieNeu-TTS-Rust VPS (48 kHz WAV)
        TtsVoiceOption(
            id = "vps_lac_phi_s2",
            displayName = "Lạc Phi (Nữ • Clone)",
            regionLabel = "VPS VieNeu • 48kHz",
            gender = SpeakerGender.FEMALE,
            backend = TtsBackendType.VIENEU_VPS,
            remoteVoiceId = "lac_phi_s2"
        ),
        TtsVoiceOption(
            id = "vps_truc_ly",
            displayName = "Trúc Ly (Nữ • Bắc)",
            regionLabel = "VPS VieNeu • 48kHz",
            gender = SpeakerGender.FEMALE,
            backend = TtsBackendType.VIENEU_VPS,
            remoteVoiceId = "truc_ly"
        ),
        TtsVoiceOption(
            id = "vps_ngoc_huyen",
            displayName = "Ngọc Huyền (Nữ • Bắc)",
            regionLabel = "VPS VieNeu • 48kHz",
            gender = SpeakerGender.FEMALE,
            backend = TtsBackendType.VIENEU_VPS,
            remoteVoiceId = "ngoc_huyen"
        ),
        TtsVoiceOption(
            id = "vps_thuy_dung",
            displayName = "Thùy Dung (Nữ • Nam)",
            regionLabel = "VPS VieNeu • 48kHz",
            gender = SpeakerGender.FEMALE,
            backend = TtsBackendType.VIENEU_VPS,
            remoteVoiceId = "thuy_dung"
        ),
        TtsVoiceOption(
            id = "vps_hai_dang",
            displayName = "Hải Đăng (Nam • Bắc)",
            regionLabel = "VPS VieNeu • 48kHz",
            gender = SpeakerGender.MALE,
            backend = TtsBackendType.VIENEU_VPS,
            remoteVoiceId = "hai_dang"
        ),
        TtsVoiceOption(
            id = "vps_pham_tuyen",
            displayName = "Phạm Tuyên (Nam • Bắc)",
            regionLabel = "VPS VieNeu • 48kHz",
            gender = SpeakerGender.MALE,
            backend = TtsBackendType.VIENEU_VPS,
            remoteVoiceId = "pham_tuyen"
        ),
        TtsVoiceOption(
            id = "vps_thai_son",
            displayName = "Thái Sơn (Nam • Nam)",
            regionLabel = "VPS VieNeu • 48kHz",
            gender = SpeakerGender.MALE,
            backend = TtsBackendType.VIENEU_VPS,
            remoteVoiceId = "thai_son"
        ),
        // Built-in online fallback backend
        TtsVoiceOption(
            id = GOOGLE_VOICE_ID,
            displayName = "Google Dịch (Online)",
            regionLabel = "Trực tuyến • Cần mạng",
            gender = SpeakerGender.FEMALE,
            backend = TtsBackendType.GOOGLE_TRANSLATE
        )
    )

    fun findVoice(voiceId: String): TtsVoiceOption =
        voices.firstOrNull { it.id == voiceId }
            ?: voices.first { it.id == GOOGLE_VOICE_ID }

    fun isVoiceReady(context: Context, voiceId: String): Boolean = true
}
