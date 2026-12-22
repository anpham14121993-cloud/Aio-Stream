package com.nuvio.tv.core.account

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AioAccountSessionStore @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    var token: String?
        get() = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_TOKEN, value).apply() }

    var accountId: String?
        get() = prefs.getString(KEY_ACCOUNT_ID, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_ACCOUNT_ID, value).apply() }

    var code: String?
        get() = prefs.getString(KEY_CODE, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_CODE, value).apply() }

    var label: String
        get() = prefs.getString(KEY_LABEL, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_LABEL, value).apply() }

    var expiresAt: Long?
        get() {
            val raw = prefs.getLong(KEY_EXPIRES_AT, -1L)
            return if (raw > 0L) raw else null
        }
        set(value) { prefs.edit().putLong(KEY_EXPIRES_AT, value ?: -1L).apply() }

    var lastSyncAtMs: Long
        get() = prefs.getLong(KEY_LAST_SYNC_AT_MS, 0L)
        set(value) { prefs.edit().putLong(KEY_LAST_SYNC_AT_MS, value).apply() }

    var revocationMessage: String?
        get() = prefs.getString(KEY_REVOCATION_MSG, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) prefs.edit().remove(KEY_REVOCATION_MSG).apply()
            else prefs.edit().putString(KEY_REVOCATION_MSG, value).apply()
        }

    var addonsVersion: Int
        get() = prefs.getInt(KEY_ADDONS_VERSION, 0)
        set(value) { prefs.edit().putInt(KEY_ADDONS_VERSION, value).apply() }

    var addonsAdminOverrideAt: Long
        get() = prefs.getLong(KEY_ADDONS_OVERRIDE_AT, 0L)
        set(value) { prefs.edit().putLong(KEY_ADDONS_OVERRIDE_AT, value).apply() }

    var settingsVersion: Int
        get() = prefs.getInt(KEY_SETTINGS_VERSION, 0)
        set(value) { prefs.edit().putInt(KEY_SETTINGS_VERSION, value).apply() }

    var settingsAdminOverrideAt: Long
        get() = prefs.getLong(KEY_SETTINGS_OVERRIDE_AT, 0L)
        set(value) { prefs.edit().putLong(KEY_SETTINGS_OVERRIDE_AT, value).apply() }

    var homeCatalogVersion: Int
        get() = prefs.getInt(KEY_HOME_VERSION, 0)
        set(value) { prefs.edit().putInt(KEY_HOME_VERSION, value).apply() }

    var homeCatalogAdminOverrideAt: Long
        get() = prefs.getLong(KEY_HOME_OVERRIDE_AT, 0L)
        set(value) { prefs.edit().putLong(KEY_HOME_OVERRIDE_AT, value).apply() }

    val deviceId: String
        get() {
            val existing = prefs.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() }
            if (existing != null) return existing
            val created = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_ID, created).apply()
            return created
        }

    fun hasSession(): Boolean = token != null && accountId != null && code != null

    fun saveRedeem(resp: AioRedeemResponse) {
        prefs.edit()
            .putString(KEY_TOKEN, resp.token)
            .putString(KEY_ACCOUNT_ID, resp.account.id)
            .putString(KEY_CODE, resp.account.code)
            .putString(KEY_LABEL, resp.account.label)
            .putLong(KEY_EXPIRES_AT, resp.account.expiresAt ?: -1L)
            .putInt(KEY_ADDONS_VERSION, resp.addons.version)
            .putLong(KEY_ADDONS_OVERRIDE_AT, resp.addons.adminOverrideAt)
            .putInt(KEY_SETTINGS_VERSION, resp.settings.version)
            .putLong(KEY_SETTINGS_OVERRIDE_AT, resp.settings.adminOverrideAt)
            .putInt(KEY_HOME_VERSION, resp.homeCatalog.version)
            .putLong(KEY_HOME_OVERRIDE_AT, resp.homeCatalog.adminOverrideAt)
            .remove(KEY_REVOCATION_MSG)
            .commit()
    }

    fun updateAccountInfo(info: AioAccountInfo) {
        prefs.edit()
            .putString(KEY_CODE, info.code)
            .putString(KEY_LABEL, info.label)
            .putLong(KEY_EXPIRES_AT, info.expiresAt ?: -1L)
            .apply()
    }

    fun updateAddonsMeta(section: AioAddonsSection) {
        prefs.edit()
            .putInt(KEY_ADDONS_VERSION, section.version)
            .putLong(KEY_ADDONS_OVERRIDE_AT, section.adminOverrideAt)
            .apply()
    }

    fun updateSettingsMeta(section: AioJsonSection) {
        prefs.edit()
            .putInt(KEY_SETTINGS_VERSION, section.version)
            .putLong(KEY_SETTINGS_OVERRIDE_AT, section.adminOverrideAt)
            .apply()
    }

    fun updateHomeCatalogMeta(section: AioJsonSection) {
        prefs.edit()
            .putInt(KEY_HOME_VERSION, section.version)
            .putLong(KEY_HOME_OVERRIDE_AT, section.adminOverrideAt)
            .apply()
    }

    fun clearSession(revocationNotice: String? = null) {
        val keepDeviceId = deviceId
        val editor = prefs.edit().clear().putString(KEY_DEVICE_ID, keepDeviceId)
        if (!revocationNotice.isNullOrBlank()) {
            editor.putString(KEY_REVOCATION_MSG, revocationNotice)
        }
        editor.commit()
    }

    private companion object {
        const val PREFS_NAME = "aio_account_session"
        const val KEY_TOKEN = "token"
        const val KEY_ACCOUNT_ID = "account_id"
        const val KEY_CODE = "code"
        const val KEY_LABEL = "label"
        const val KEY_EXPIRES_AT = "expires_at"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_LAST_SYNC_AT_MS = "last_sync_at_ms"
        const val KEY_REVOCATION_MSG = "revocation_message"
        const val KEY_ADDONS_VERSION = "addons_version"
        const val KEY_ADDONS_OVERRIDE_AT = "addons_override_at"
        const val KEY_SETTINGS_VERSION = "settings_version"
        const val KEY_SETTINGS_OVERRIDE_AT = "settings_override_at"
        const val KEY_HOME_VERSION = "home_catalog_version"
        const val KEY_HOME_OVERRIDE_AT = "home_catalog_override_at"
    }
}
