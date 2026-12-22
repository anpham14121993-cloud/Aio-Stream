package com.nuvio.tv.core.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileSettingsCredentialPolicyTest {
    @Test
    fun `non tracker credentials are excluded from profile settings blobs`() {
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("debrid_settings", "torbox_api_key"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("debrid_settings", "premiumize_api_key"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("debrid_settings", "real_debrid_api_key"))
    }

    @Test
    fun `tracker and non credential settings remain in their existing sync surfaces`() {
        assertFalse(shouldExcludePreferenceFromProfileSettingsSync("trakt_settings", "trakt_access_token"))
        assertFalse(shouldExcludePreferenceFromProfileSettingsSync("debrid_settings", "debrid_enabled"))
    }

    @Test
    fun `audio passthrough and denied handling are device-local, excluded from profile settings blobs`() {
        val deviceLocalAudioKeys = listOf(
            "force_optical_passthrough",
            "allow_ac3_passthrough",
            "allow_eac3_passthrough",
            "allow_truehd_passthrough",
            "allow_dts_passthrough",
            "allow_dts_hd_passthrough",
            "denied_codec_handling",
            "mat_passthrough_enabled",
        )
        deviceLocalAudioKeys.forEach { key ->
            assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", key))
            // the exclusion is scoped to player_settings only
            assertFalse(shouldExcludePreferenceFromProfileSettingsSync("theme_settings", key))
        }
    }

    @Test
    fun `box specific fork settings stay on the box`() {
        listOf(
            "assessment_revert_snapshot",
            "audio_rejections_seen",
            "audio_rejections_confirmed",
            "audio_rejection_reset_token",
            "migration_back_buffer_budget_done",
            "inject_hdr10_metadata_on_strip",
        ).forEach { assertTrue(it, shouldExcludePreferenceFromProfileSettingsSync("player_settings", it)) }
        assertFalse(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "subtitle_preferred_language"))
        assertFalse(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "player_chapters_enabled"))
    }

    @Test
    fun `surround format settings stay device local under player settings`() {
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "surround_format_mode"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "surround_channel_target"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "surround_tv_arc_soundbar"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "allow_ac3_passthrough"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "allow_eac3_passthrough"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "allow_truehd_passthrough"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "allow_dts_passthrough"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "allow_dtshd_passthrough"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "denied_codec_handling"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "audio_rejections_seen"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "audio_rejections_confirmed"))
    }

    @Test
    fun `system passthrough stays device local like the other audio chain switches`() {
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "use_system_passthrough"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "dts_hd_tv_passthrough"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "tunneling_enabled"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "force_optical_passthrough"))
        assertFalse(shouldExcludePreferenceFromProfileSettingsSync("debrid_settings", "use_system_passthrough"))
    }

    @Test
    fun `surround format keys are not excluded under an unrelated feature`() {
        assertFalse(shouldExcludePreferenceFromProfileSettingsSync("debrid_settings", "surround_format_mode"))
        assertFalse(shouldExcludePreferenceFromProfileSettingsSync("layout_settings", "audio_rejections_confirmed"))
    }

    @Test
    fun `tunnel memo and rejection reset token stay device local`() {
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "tunnel_dead_audio_classes"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "tunnel_dead_audio_signature"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "tunnel_dead_audio_saved_at_ms"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "tunnel_dead_audio_app_version"))
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("player_settings", "audio_rejection_reset_token"))
    }

    @Test
    fun `4k trailers stay on the device while other trailer settings sync`() {
        assertTrue(shouldExcludePreferenceFromProfileSettingsSync("trailer_settings", "trailer_allow_4k"))
        assertFalse(shouldExcludePreferenceFromProfileSettingsSync("trailer_settings", "trailer_enabled"))
    }

    @Test
    fun `portable audio and subtitle settings sync while device specific keys stay local`() {
        listOf(
            "subtitle_preferred_language",
            "subtitle_secondary_language",
            "subtitle_tertiary_language",
            "subtitle_use_forced_subtitles",
            "subtitle_show_only_preferred_languages",
            "addon_subtitles_enabled",
            "subtitle_prefer_addon",
            "subtitle_strip_sdh",
            "subtitle_organization_mode",
            "subtitle_font",
            "subtitle_size",
            "subtitle_vertical_offset",
            "subtitle_bold",
            "subtitle_text_color",
            "subtitle_background_color",
            "subtitle_outline_enabled",
            "subtitle_outline_color",
            "subtitle_outline_size",
            "subtitle_shadow_enabled",
            "subtitle_shadow_opacity",
            "subtitle_shadow_size",
            "subtitle_hdr_style_enabled",
            "subtitle_hdr_text_color",
            "subtitle_hdr_brightness",
            "use_libass",
            "night_mode",
            "decoder_priority",
            "downmix_enabled",
            "audio_output_channels",
            "maintain_original_audio_on_downmix",
            "remember_audio_delay_per_device",
            "nuvio_performance_mode_enabled",
            "buffer_engine_enabled",
            "min_buffer_ms",
            "max_buffer_ms",
            "buffer_for_playback_ms",
            "buffer_for_playback_after_rebuffer_ms",
            "back_buffer_duration_ms",
            "retain_back_buffer_from_keyframe",
            "buffer_budget_managed",
            "target_buffer_size_mb",
            "allow_large_target_buffer",
            "vod_cache_enabled",
            "vod_cache_size_mode",
            "vod_cache_size_mb",
            "auto_speedup_enabled",
            "parallel_network_enabled",
            "use_parallel_connections",
            "parallel_connection_count",
            "parallel_chunk_size_kb",
            "enable_http2"
        ).forEach { key ->
            assertFalse(key, shouldExcludePreferenceFromProfileSettingsSync("player_settings", key))
        }

        listOf(
            "subtitle_font_id",
            "subtitle_preferred_language_before_off",
            "libass_render_type",
            "libass_render_mode",
            "libass_render_scale",
            "external_player_forward_subtitles",
            "last_playback_diagnostics_json",
            "enable_buffer_logs",
            "subtitle_any_future_key"
        ).forEach { key ->
            assertTrue(key, shouldExcludePreferenceFromProfileSettingsSync("player_settings", key))
        }
    }
}
