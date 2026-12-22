package com.nuvio.tv.core.sync

import android.util.Log
import com.nuvio.tv.core.account.AioAccountApiClient
import com.nuvio.tv.core.account.AioAccountSessionStore
import com.nuvio.tv.core.account.AioAddonItem
import com.nuvio.tv.core.account.AioAddonsSection
import com.nuvio.tv.core.account.AioPutResult
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.logging.forLog
import com.nuvio.tv.core.proxy.GitHubAddonRepoEntry
import com.nuvio.tv.core.proxy.LocalJsAddonHandler
import com.nuvio.tv.core.proxy.LocalStreamProxy
import com.nuvio.tv.core.util.canonicalizeAddonUrl
import com.nuvio.tv.data.local.AddonPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "AddonSyncService"

@Singleton
class AddonSyncService @Inject constructor(
    private val apiClient: AioAccountApiClient,
    private val sessionStore: AioAccountSessionStore,
    private val authManager: AuthManager,
    private val addonPreferences: AddonPreferences,
    private val localJsAddonHandler: LocalJsAddonHandler
) {
    private fun canonicalizeUrl(url: String): String = canonicalizeAddonUrl(url)

    private fun isLocalLoopbackUrl(url: String): Boolean {
        val lower = url.trim().lowercase()
        return lower.startsWith("http://127.0.0.1") || lower.startsWith("http://localhost")
    }

    /**
     * Push local addon list (both remote Stremio URLs and GitHub Local JS addons)
     * to aiostream-admin backend using Type A 2-way sync + Admin Override check.
     */
    suspend fun pushToRemote(): Result<Unit> = withContext(Dispatchers.IO) {
        if (!authManager.hasLiveSession()) return@withContext Result.success(Unit)
        try {
            val localUrls = addonPreferences.installedAddonUrls.first()
            val userSetNames = addonPreferences.userSetNames.first()
            val enabledStates = addonPreferences.addonEnabledStates.first()

            val items = mutableListOf<AioAddonItem>()
            localUrls.forEachIndexed { index, rawUrl ->
                val canonicalUrl = canonicalizeUrl(rawUrl)
                val enabled = enabledStates[canonicalUrl] ?: true
                val customName = (userSetNames[canonicalUrl] ?: userSetNames[rawUrl]).orEmpty().trim()
                val jsAddonId = LocalJsAddonHandler.extractAddonIdFromBaseUrl(rawUrl)
                if (jsAddonId != null) {
                    val installed = localJsAddonHandler.getInstalled(jsAddonId)
                    if (installed != null) {
                        items += AioAddonItem(
                            type = "github_js",
                            addonId = installed.id,
                            scriptUrl = installed.scriptUrl,
                            repoUrl = installed.repoUrl,
                            name = customName.ifBlank { installed.name },
                            enabled = enabled,
                            sortOrder = index
                        )
                    }
                } else if (!isLocalLoopbackUrl(rawUrl) &&
                    (rawUrl.startsWith("http://", ignoreCase = true) || rawUrl.startsWith("https://", ignoreCase = true))
                ) {
                    items += AioAddonItem(
                        type = "url",
                        url = rawUrl,
                        name = customName,
                        enabled = enabled,
                        sortOrder = index
                    )
                }
            }

            when (val result = apiClient.putAddons(items, sessionStore.addonsAdminOverrideAt)) {
                is AioPutResult.Success -> {
                    sessionStore.updateAddonsMeta(result.section)
                    Log.d(TAG, "Pushed ${items.size} addons (v${result.section.version})")
                }
                is AioPutResult.AdminOverride -> {
                    Log.i(TAG, "Admin override detected for addons; applying remote version v${result.section.version}")
                    applyRemoteAddonsSection(result.section)
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to push addons to remote", e.forLog())
            Result.failure(e)
        }
    }

    /**
     * Pull remote addon list (or apply a prefetched section from redeem),
     * automatically downloading any missing/updated GitHub Local JS addons,
     * applying names/enabled states, and returning the resolved ordered URL list.
     */
    suspend fun fetchAndApplyRemoteAddonUrls(
        prefetched: AioAddonsSection? = null
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        try {
            val section = prefetched ?: apiClient.getAddons()
            val resolvedUrls = applyRemoteAddonsSection(section)
            Result.success(resolvedUrls)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch addons from remote", e.forLog())
            Result.failure(e)
        }
    }

    private suspend fun applyRemoteAddonsSection(section: AioAddonsSection): List<String> {
        val sortedItems = section.items.sortedBy { it.sortOrder }
        val hasGithubJs = sortedItems.any { it.type.equals("github_js", ignoreCase = true) }
        val proxyPort = if (hasGithubJs) {
            LocalStreamProxy.shared.configureLocalJsAddonHandler(localJsAddonHandler)
            runCatching {
                LocalStreamProxy.shared.ensureStarted(LocalJsAddonHandler.LOCAL_ADDON_DEFAULT_PORT)
            }.getOrDefault(LocalJsAddonHandler.LOCAL_ADDON_DEFAULT_PORT)
        } else {
            LocalJsAddonHandler.LOCAL_ADDON_DEFAULT_PORT
        }

        val resolvedUrls = mutableListOf<String>()
        val nameMap = mutableMapOf<String, String>()
        val enabledMap = mutableMapOf<String, Boolean>()
        val desiredJsIds = mutableSetOf<String>()

        for (item in sortedItems) {
            if (item.type.equals("github_js", ignoreCase = true)) {
                val scriptUrl = item.scriptUrl?.trim().orEmpty()
                val addonId = item.addonId?.trim().orEmpty()
                if (scriptUrl.isBlank() || addonId.isBlank()) continue
                val existing = localJsAddonHandler.getInstalled(addonId)
                val targetMeta = if (existing == null || existing.scriptUrl != scriptUrl) {
                    val installRes = localJsAddonHandler.downloadAndInstallAddon(
                        GitHubAddonRepoEntry(
                            id = addonId,
                            name = item.name.ifBlank { addonId },
                            version = "",
                            description = "",
                            types = emptyList(),
                            scriptUrl = scriptUrl,
                            repoUrl = item.repoUrl?.takeIf { it.isNotBlank() } ?: scriptUrl
                        )
                    )
                    if (installRes.isFailure) {
                        Log.w(TAG, "Failed to install GitHub JS addon $addonId from $scriptUrl", installRes.exceptionOrNull())
                    }
                    installRes.getOrNull() ?: existing
                } else {
                    existing
                }
                if (targetMeta != null) {
                    desiredJsIds += targetMeta.id
                    val localUrl = LocalJsAddonHandler.addonBaseUrl(targetMeta.id, proxyPort)
                    val canonical = canonicalizeUrl(localUrl)
                    resolvedUrls += localUrl
                    if (item.name.isNotBlank()) nameMap[canonical] = item.name
                    enabledMap[canonical] = item.enabled
                }
            } else {
                val url = item.url?.trim().orEmpty()
                if (url.isBlank()) continue
                val canonical = canonicalizeUrl(url)
                resolvedUrls += url
                if (item.name.isNotBlank()) nameMap[canonical] = item.name
                enabledMap[canonical] = item.enabled
            }
        }

        // Remove stale local JS addons when the remote section is authoritative
        val isRemoteOverride = section.adminOverrideAt > sessionStore.addonsAdminOverrideAt
        if (isRemoteOverride || section.items.isNotEmpty()) {
            localJsAddonHandler.listInstalled().forEach { installed ->
                if (installed.id !in desiredJsIds) {
                    runCatching { localJsAddonHandler.removeInstalledAddon(installed.id) }
                }
            }
        }

        if (resolvedUrls.isNotEmpty() || isRemoteOverride) {
            addonPreferences.setUserSetNames(nameMap)
            addonPreferences.setAddonEnabledStates(enabledMap)
        }
        sessionStore.updateAddonsMeta(section)
        return resolvedUrls
    }
}
