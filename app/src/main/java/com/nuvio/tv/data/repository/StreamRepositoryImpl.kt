package com.nuvio.tv.data.repository

import android.content.Context
import android.util.Log
import com.nuvio.tv.R
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.network.safeAddonApiCall
import com.nuvio.tv.core.logging.redactLinksForLog
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.mapper.toDomain
import com.nuvio.tv.data.mediaserver.ServerException
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.ServerStreamSource
import com.nuvio.tv.data.mediaserver.ServerStreams
import com.nuvio.tv.data.mediaserver.messageRes
import com.nuvio.tv.data.mediaserver.serverFailure
import com.nuvio.tv.data.mediaserver.serverSourceLogLine
import com.nuvio.tv.data.mediaserver.serverSourceOutcome
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.core.formatcheck.FormatCheckStore
import com.nuvio.tv.core.formatcheck.FormatCheckStreamRules
import com.nuvio.tv.core.formatcheck.FormatFamily
import com.nuvio.tv.core.formatcheck.StreamAction
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.core.streams.supportsStreamResource
import com.nuvio.tv.domain.model.enabledAddons
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.StreamRepository
import com.nuvio.tv.core.health.AddonHealthStore
import com.nuvio.tv.core.health.HealthOutcome
import com.nuvio.tv.core.util.canonicalizeAddonUrl
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder
import java.security.MessageDigest
import javax.inject.Inject

private const val TAG = "StreamRepositoryImpl"

/** Deadline for loading one media server's streams. */
private const val SERVER_SOURCE_FETCH_TIMEOUT_MS = 15_000L

class StreamRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: AddonApi,
    private val addonRepository: AddonRepository,
    private val profileManager: ProfileManager,
    private val tmdbService: TmdbService,
    private val healthStore: AddonHealthStore,
    private val serverStreams: ServerStreams,
    private val playerSettingsDataStore: PlayerSettingsDataStore
) : StreamRepository {

    /**
     * Per-addon deadline for a single stream fetch, from the Addon response timeout
     * setting (60s by default). Without one each addon inherits only the shared
     * client's connect(30s) + read(60s) budget. It must not be short: aggregators
     * such as AIOStreams only answer once every source behind them has answered or
     * hit its own timeout, so a short deadline throws away their whole result when
     * one upstream service is slow or down. Results stream out as each addon lands,
     * so a slow addon never holds back the others.
     */
    private suspend fun addonStreamTimeoutMs(): Long {
        val seconds = try {
            playerSettingsDataStore.playerSettings.first().addonStreamTimeoutSeconds
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PlayerSettings.DEFAULT_ADDON_STREAM_TIMEOUT_SECONDS
        }
        return seconds * 1_000L
    }

    // Detached scope for passive health writes so recording a stream
    // outcome never adds latency to the fetch or delays the channel close.
    private val healthScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Fire-and-forget a passive health sample for one addon stream fetch.
     * Maps the ADDON_MS outcome vocabulary onto HealthOutcome; cancelled
     * and any unknown outcome are dropped (an external cap-cancel is not
     * the addon's fault). Keyed by canonical base URL, matching the store.
     */
    private fun recordAddonHealth(baseUrl: String, outcome: String, latencyMs: Long) {
        val mapped = when (outcome) {
            "ok", "ok_inline" -> HealthOutcome.SUCCESS
            "empty" -> HealthOutcome.EMPTY
            "timeout", "error" -> HealthOutcome.FAILURE
            else -> return
        }
        healthScope.launch {
            healthStore.record(
                AddonHealthStore.addonKey(canonicalizeAddonUrl(baseUrl)),
                mapped,
                latencyMs
            )
        }
    }

    private val streamSearchSessions = StreamSearchSessionCache()

    private enum class StreamFailureKind {
        MISSING,
        REQUEST_FAILED
    }

    private data class StreamAttemptFailure(
        val addonName: String,
        val kind: StreamFailureKind,
        val detail: String
    )

    private data class StreamSourceConfigurationSnapshot(
        val profileId: Int,
        val addons: List<Addon>
    )

    override fun getStreamsFromAllAddons(
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?,
        forceRefresh: Boolean
    ): Flow<NetworkResult<List<AddonStreams>>> = flow {
        val sourceConfiguration = captureSourceConfiguration()
        val isNativeServerRequest = serverStreams.isNativeRequest(videoId)
        val requestKey = buildStreamSearchRequestKey(
            sourceConfiguration,
            type,
            videoId,
            season,
            episode
        )

        emitAll(
            streamSearchSessions.observe(
                key = requestKey,
                forceRefresh = forceRefresh
            ) {
                fetchStreamsFromAllSources(
                    type = type,
                    videoId = videoId,
                    season = season,
                    episode = episode,
                    addons = if (isNativeServerRequest) emptyList() else sourceConfiguration.addons,
                    serverSources = serverStreams.sources(type, videoId, season, episode, forceRefresh)
                )
            }
        )
    }.withoutHiddenFormats()

    private suspend fun hiddenFormatRules(): Map<FormatFamily, StreamAction> = try {
        FormatCheckStore.rules(context).first()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyMap()
    }

    private fun Flow<NetworkResult<List<AddonStreams>>>.withoutHiddenFormats(): Flow<NetworkResult<List<AddonStreams>>> {
        val upstream = this
        return flow {
            val rules = hiddenFormatRules()
            if (StreamAction.HIDE !in rules.values) {
                emitAll(upstream)
            } else {
                emitAll(upstream.map { result ->
                    if (result is NetworkResult.Success) NetworkResult.Success(FormatCheckStreamRules.withoutHidden(result.data, rules)) else result
                })
            }
        }
    }

    override fun getStreamsForPrefetch(
        type: String, videoId: String, season: Int?, episode: Int?
    ): Flow<NetworkResult<List<AddonStreams>>> = flow {
        val config = captureSourceConfiguration()
        val isNativeServerRequest = serverStreams.isNativeRequest(videoId)
        emitAll(fetchStreamsFromAllSources(
            type, videoId, season, episode,
            if (isNativeServerRequest) emptyList() else config.addons,
            serverStreams.sources(type, videoId, season, episode)
        ))
    }.withoutHiddenFormats()

    override suspend fun getCachedStreamsFromAllAddons(
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?
    ): List<AddonStreams>? = streamSearchSessions.peek(
        buildStreamSearchRequestKey(captureSourceConfiguration(), type, videoId, season, episode)
    )?.let { FormatCheckStreamRules.withoutHidden(it, hiddenFormatRules()) }

    private fun buildStreamSearchRequestKey(
        sourceConfiguration: StreamSourceConfigurationSnapshot,
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?
    ): StreamSearchRequestKey = StreamSearchRequestKey(
        profileId = sourceConfiguration.profileId,
        type = type.lowercase(),
        videoId = videoId,
        season = season,
        episode = episode,
        sourceConfiguration = buildSourceConfigurationKey(
            addons = sourceConfiguration.addons,
            serverRevision = serverStreams.revision
        )
    )

    private suspend fun captureSourceConfiguration(): StreamSourceConfigurationSnapshot {
        while (true) {
            val profileId = profileManager.activeProfileId.value
            val addons = addonRepository.getInstalledAddons().first().enabledAddons()

            if (profileManager.activeProfileId.value != profileId) continue

            return StreamSourceConfigurationSnapshot(
                profileId = profileId,
                addons = addons
            )
        }
    }

    private fun fetchStreamsFromAllSources(
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?,
        addons: List<Addon>,
        serverSources: List<ServerStreamSource>
    ): Flow<NetworkResult<List<AddonStreams>>> = flow {
        emit(NetworkResult.Loading)
        // Timing: whole-scrape wall time. Grep anchor: SCRAPE_TOTAL.
        val scrapeT0 = android.os.SystemClock.elapsedRealtime()
        serverStreams.logSkippedSources(type, videoId, season, episode)

        val addonTimeoutMs = addonStreamTimeoutMs()

        try {
            val streamAddons = addons.filter { addon ->
                addon.supportsStreamResource(type, videoId)
            }

            val attemptedAddonNames = streamAddons.map { it.displayName } + serverSources.map { it.name }
            val attemptedFailures = java.util.Collections.synchronizedList(
                mutableListOf<StreamAttemptFailure>()
            )

            // Accumulate results as they arrive
            val accumulatedResults = mutableListOf<AddonStreams>()

            coroutineScope {
                // Channel to receive results as they complete
                val resultChannel = Channel<AddonStreams>(Channel.UNLIMITED)
                
                // Track number of pending jobs
                val totalJobs = streamAddons.size + serverSources.size
                val completedJobs = java.util.concurrent.atomic.AtomicInteger(0)
                if (totalJobs == 0) {
                    resultChannel.close()
                }
                fun finishJob() {
                    if (completedJobs.incrementAndGet() >= totalJobs) {
                        resultChannel.close()
                    }
                }

                // Launch addon jobs
                streamAddons.forEach { addon ->
                    launch {
                        // Timing: per-addon wall time, from job launch to
                        // completion, timeout, error or cancellation. Grep anchor:
                        // ADDON_MS. Logged in the finally so every exit path,
                        // including the rethrown cancellation, produces a line.
                        val addonT0 = android.os.SystemClock.elapsedRealtime()
                        var addonOutcome = "cancelled"
                        var addonStreamCount = 0
                        try {
                          withTimeout(addonTimeoutMs) {
                            val streamsResult = fetchStreamsFromAddon(addon, type, videoId, addonTimeoutMs)
                            when (streamsResult) {
                                is NetworkResult.Success -> {
                                    if (streamsResult.data.isNotEmpty()) {
                                        val namedStreams = streamsResult.data.map {
                                            it.copy(addonName = addon.displayName, addonLogo = addon.logo)
                                        }
                                        addonOutcome = "ok"
                                        addonStreamCount = namedStreams.size
                                        resultChannel.send(
                                            AddonStreams(
                                                addonName = addon.displayName,
                                                addonLogo = addon.logo,
                                                streams = namedStreams
                                            )
                                        )
                                    } else {
                                        // Stream endpoint returned empty - try inline
                                        // streams from meta response as fallback.
                                        val inlineStreams = fetchInlineStreamsFromMeta(
                                            addon, type, videoId
                                        )
                                        if (inlineStreams.isNotEmpty()) {
                                            addonOutcome = "ok_inline"
                                            addonStreamCount = inlineStreams.size
                                            resultChannel.send(
                                                AddonStreams(
                                                    addonName = addon.displayName,
                                                    addonLogo = addon.logo,
                                                    streams = inlineStreams
                                                )
                                            )
                                        } else {
                                            addonOutcome = "empty"
                                            attemptedFailures += buildMissingStreamFailure(addon)
                                        }
                                    }
                                }
                                is NetworkResult.Error -> {
                                    addonOutcome = "error"
                                    attemptedFailures += buildAddonFailure(addon, streamsResult)
                                }
                                NetworkResult.Loading -> Unit
                            }
                          }
                        } catch (e: TimeoutCancellationException) {
                            // MUST precede the broad catch below: TimeoutCancellationException
                            // is a CancellationException, and rethrowing it would cancel the
                            // enclosing coroutineScope and every sibling addon job with it.
                            //
                            // Distinguish this addon's OWN deadline from an EXTERNAL
                            // cancellation. The prefetch cap wraps the collect in
                            // withTimeoutOrNull, whose TimeoutCancellationException propagates
                            // in here when the cap fires (e.g. at 3s). Without this check a 3s
                            // cap-cancel reads as a timeout of this addon and a genuinely
                            // dead addon looks the same as one that was
                            // simply cut short. On a real own-timeout only the inner withTimeout
                            // scope expired, so this coroutine is still active; on an external
                            // cancel the coroutine itself is cancelled.
                            if (!isActive) {
                                addonOutcome = "cancelled"
                                throw e
                            }
                            addonOutcome = "timeout"
                            Log.w(TAG, "Addon ${addon.name} exceeded ${addonTimeoutMs}ms - abandoning")
                            attemptedFailures += StreamAttemptFailure(
                                addonName = addon.displayName,
                                kind = StreamFailureKind.REQUEST_FAILED,
                                detail = context.getString(com.nuvio.tv.R.string.stream_error_detail_addon_timeout)
                            )
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            addonOutcome = "error"
                            Log.e(TAG, "Addon ${addon.name} failed: ${e.message?.redactLinksForLog()}")
                            attemptedFailures += StreamAttemptFailure(
                                addonName = addon.displayName,
                                kind = StreamFailureKind.REQUEST_FAILED,
                                detail = e.message ?: context.getString(com.nuvio.tv.R.string.stream_error_detail_addon_request_failed)
                            )
                        } finally {
                            val addonMs = android.os.SystemClock.elapsedRealtime() - addonT0
                            Log.i(
                                TAG,
                                "ADDON_MS name=${addon.displayName} " +
                                    "ms=$addonMs " +
                                    "streams=$addonStreamCount outcome=$addonOutcome"
                            )
                            recordAddonHealth(addon.baseUrl, addonOutcome, addonMs)
                            finishJob()
                        }
                    }
                }

                serverSources.forEach { source ->
                    launch {
                        val serverT0 = android.os.SystemClock.elapsedRealtime()
                        var finished = false
                        var timedOut = false
                        var streamCount = 0
                        var failure: Throwable? = null
                        try {
                            val streams = withTimeoutOrNull(SERVER_SOURCE_FETCH_TIMEOUT_MS) { source.load() }
                                ?: run {
                                    timedOut = true
                                    throw ServerException(ServerFailure.UNREACHABLE)
                                }
                            streamCount = streams.size
                            finished = true
                            if (streams.isNotEmpty()) {
                                resultChannel.send(AddonStreams(addonName = source.name, addonLogo = null, streams = streams))
                            } else {
                                attemptedFailures += StreamAttemptFailure(
                                    addonName = source.name,
                                    kind = StreamFailureKind.MISSING,
                                    detail = context.getString(R.string.stream_error_detail_no_streams_for_id)
                                )
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            finished = true
                            if (!timedOut) failure = e
                            attemptedFailures += StreamAttemptFailure(
                                addonName = source.name,
                                kind = StreamFailureKind.REQUEST_FAILED,
                                detail = context.getString(e.serverFailure().messageRes())
                            )
                        } finally {
                            val outcome = if (finished) {
                                serverSourceOutcome(streamCount, source.matchedItems, failure, timedOut)
                            } else {
                                "cancelled"
                            }
                            Log.i(
                                ServerStreams.TAG,
                                serverSourceLogLine(
                                    source.name,
                                    android.os.SystemClock.elapsedRealtime() - serverT0,
                                    streamCount,
                                    outcome,
                                    failure
                                )
                            )
                            finishJob()
                        }
                    }
                }

                // Emit results as they arrive. Greedily drain whatever has already queued.
                for (result in resultChannel) {
                    val batch = mutableListOf(result)
                    while (true) {
                        val more = resultChannel.tryReceive().getOrNull() ?: break
                        batch += more
                    }
                    batch.forEach { arrivedResult ->
                        mergePresentedResult(accumulatedResults, arrivedResult)
                    }
                    emit(NetworkResult.Success(accumulatedResults.toList()))
                    Log.d(TAG, "Emitted ${accumulatedResults.size} addon(s), latest batch of ${batch.size}: ${batch.joinToString { "${it.addonName}(${it.streams.size})" }}")
                }
            }

            Log.i(
                TAG,
                "SCRAPE_TOTAL ms=${android.os.SystemClock.elapsedRealtime() - scrapeT0} " +
                    "groups=${accumulatedResults.size} " +
                    "streams=${accumulatedResults.sumOf { it.streams.size }}"
            )

            // Emit final result (even if empty)
            if (accumulatedResults.isEmpty()) {
                val errorMessage = buildAggregateFailureMessage(
                    type = type,
                    id = videoId,
                    attemptedAddonNames = attemptedAddonNames,
                    failures = attemptedFailures.toList()
                )
                if (errorMessage != null) {
                    emit(NetworkResult.Error(errorMessage))
                } else {
                    emit(NetworkResult.Success(emptyList()))
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Failed to fetch streams: ${e.message}", e)
            emit(NetworkResult.Error(e.message ?: context.getString(com.nuvio.tv.R.string.stream_error_fetch_failed)))
        }
    }

    private fun buildSourceConfigurationKey(
        addons: List<Addon>,
        serverRevision: Int
    ): String = buildString {
        append("addons:")
        addons.forEach { addon ->
            append("|addon:").append(addon)
        }
        append("|servers:").append(serverRevision)
    }.sha256()

    private fun String.sha256(): String =
        MessageDigest.getInstance("SHA-256")
            .digest(toByteArray(Charsets.UTF_8))
            .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun mergePresentedResult(
        accumulatedResults: MutableList<AddonStreams>,
        result: AddonStreams
    ) {
        val existingIndex = accumulatedResults.indexOfFirst { it.addonName == result.addonName }
        if (existingIndex >= 0) {
            val existing = accumulatedResults[existingIndex]
            val merged = existing.copy(
                streams = mergeStreams(existing.streams + existing.thumbnailCopyStreams, result.streams)
            )
            accumulatedResults[existingIndex] = keptPerSource(merged)
        } else {
            accumulatedResults.add(keptPerSource(result))
        }
    }

    private fun keptPerSource(group: AddonStreams): AddonStreams {
        if (group.streams.size <= MAX_STREAMS_PER_SOURCE) return group
        Log.i(TAG, "STREAM_CAP source=${group.addonName} streams=${group.streams.size} kept=$MAX_STREAMS_PER_SOURCE")
        return group.copy(streams = capStreamsPerSource(group.streams))
    }

    private fun mergeStreams(existing: List<Stream>, incoming: List<Stream>): List<Stream> {
        val streamsByKey = LinkedHashMap<String, Stream>()
        existing.forEach { stream -> streamsByKey[stream.dedupKey()] = stream }
        incoming.forEach { stream ->
            val key = stream.dedupKey()
            val prior = streamsByKey[key]
            streamsByKey[key] = if (prior == null) stream else mergeDuplicateStreams(prior, stream)
        }
        return streamsByKey.values.toList()
    }

    /**
     * Last-write-wins would drop the richer duplicate: the same
     * torrent arriving twice (e.g. via the meta-inline fallback) could lose an
     * earlier copy's behaviorHints (filename, videoSize, bingeGroup) and its
     * already-resolved debrid cache badge. Incoming stays authoritative;
     * fields it lacks are backfilled from the prior copy.
     */
    private fun mergeDuplicateStreams(prior: Stream, incoming: Stream): Stream {
        val mergedHints = when {
            incoming.behaviorHints == null -> prior.behaviorHints
            prior.behaviorHints == null -> incoming.behaviorHints
            else -> incoming.behaviorHints.copy(
                notWebReady = incoming.behaviorHints.notWebReady ?: prior.behaviorHints.notWebReady,
                bingeGroup = incoming.behaviorHints.bingeGroup ?: prior.behaviorHints.bingeGroup,
                countryWhitelist = incoming.behaviorHints.countryWhitelist ?: prior.behaviorHints.countryWhitelist,
                proxyHeaders = incoming.behaviorHints.proxyHeaders ?: prior.behaviorHints.proxyHeaders,
                videoHash = incoming.behaviorHints.videoHash ?: prior.behaviorHints.videoHash,
                videoSize = incoming.behaviorHints.videoSize ?: prior.behaviorHints.videoSize,
                filename = incoming.behaviorHints.filename ?: prior.behaviorHints.filename
            )
        }
        return incoming.copy(
            title = incoming.title ?: prior.title,
            description = incoming.description ?: prior.description,
            fileIdx = incoming.fileIdx ?: prior.fileIdx,
            behaviorHints = mergedHints,
            sources = incoming.sources ?: prior.sources,
            quality = incoming.quality ?: prior.quality,
            qualityValue = if (incoming.qualityValue >= 0) incoming.qualityValue else prior.qualityValue,
            clientResolve = incoming.clientResolve ?: prior.clientResolve,
            badges = incoming.badges.ifEmpty { prior.badges }
        )
    }

    private fun Stream.dedupKey(): String {
        val base = infoHash?.lowercase()?.let { hash -> "$hash:${fileIdx ?: ""}" }
            ?: clientResolve?.infoHash?.lowercase()?.let { hash -> "$hash:${clientResolve.fileIdx}" }
            ?: url
            ?: externalUrl
            ?: ytId
            ?: serverTarget?.key()
            ?: "${addonName}:${name}:${title}"
        val nameSuffix = if (base == url) {
            val discriminator = name?.takeIf { it.isNotBlank() }
            if (discriminator != null) "|$discriminator" else ""
        } else ""
        return "$base$nameSuffix"
    }

    override suspend fun getStreamsFromAddon(
        addon: Addon,
        type: String,
        videoId: String
    ): NetworkResult<List<Stream>> = fetchStreamsFromAddon(addon, type, videoId, addonStreamTimeoutMs())

    private suspend fun fetchStreamsFromAddon(
        addon: Addon,
        type: String,
        videoId: String,
        timeoutMs: Long
    ): NetworkResult<List<Stream>> {
        val cleanBaseUrl = addon.baseUrl.trimEnd('/')
        val queryStart = cleanBaseUrl.indexOf('?')
        val basePath = if (queryStart >= 0) cleanBaseUrl.substring(0, queryStart).trimEnd('/') else cleanBaseUrl
        val baseQuery = if (queryStart >= 0) cleanBaseUrl.substring(queryStart) else ""
        val encodedType = encodePathSegment(type)
        val encodedVideoId = encodePathSegment(videoId)
        val streamUrl = "$basePath/stream/$encodedType/$encodedVideoId.json$baseQuery"
        Log.d(TAG, "Fetching streams type=$type videoId=$videoId url=${streamUrl.redactLinksForLog()}")

        // Display info comes from the installed addon the caller already holds. Calling
        // addonRepository.fetchAddon() here caused an unconditional manifest GET ahead of every
        // queried addon's stream request: fetchAddon is the low-level fetch that does not consult
        // the cache, so this sidestepped the manifest-cache policy in AddonRepositoryImpl.
        val resolvedAddonName = addon.displayName
        val addonLogo = addon.logo

        return when (val result = safeAddonApiCall(context, timeoutMs) { api.getStreams(streamUrl) }) {
            is NetworkResult.Success -> {
                val streams = result.data.streams?.map { 
                    it.toDomain(resolvedAddonName, addonLogo) 
                } ?: emptyList()
                Log.d(TAG, "Streams success addon=$resolvedAddonName count=${streams.size} url=${streamUrl.redactLinksForLog()}")
                NetworkResult.Success(streams)
            }
            is NetworkResult.Error -> {
                Log.w(
                    TAG,
                    "Streams failed addon=$resolvedAddonName code=${result.code} message=${result.message} url=$streamUrl"
                        .redactLinksForLog()
                )
                result
            }
            NetworkResult.Loading -> NetworkResult.Loading
        }
    }

    /**
     * Fetch meta for the given content and extract inline streams from the
     * matching video entry.  Returns an empty list when the addon doesn't
     * support meta or the video has no inline streams.
     */
    private suspend fun fetchInlineStreamsFromMeta(
        addon: Addon,
        type: String,
        videoId: String
    ): List<Stream> {
        // For inline streams the meta is fetched using the content-level ID
        // (everything before the video-specific suffix).  For "other" type
        // the videoId IS the content ID; for series it is contentId:S:E.
        // Video ID formats:
        //   tt1234567:1:5      → metaId = tt1234567
        //   mal:63375:1:5      → metaId = mal:63375
        //   kitsu:12345:2      → metaId = kitsu:12345
        // Strategy: drop up to 2 trailing numeric segments (season, episode)
        // but never reduce below 2 segments for prefixed IDs (mal:X, kitsu:X).
        val metaId = run {
            val parts = videoId.split(":")
            if (parts.size <= 1) return@run videoId
            // Count trailing numeric segments
            val trailingNumericCount = parts.reversed().takeWhile { it.toIntOrNull() != null }.size
            // Keep at least 2 segments for prefixed IDs (e.g. "mal:63375"),
            // or 1 segment for IMDB-style IDs (e.g. "tt1234567")
            val firstSegment = parts.first()
            val minSegments = if (firstSegment.startsWith("tt") || firstSegment.toIntOrNull() != null) 1 else 2
            val segmentsToDrop = trailingNumericCount.coerceAtMost((parts.size - minSegments).coerceAtLeast(0))
            if (segmentsToDrop > 0) {
                parts.dropLast(segmentsToDrop).joinToString(":")
            } else {
                videoId
            }
        }
        val cleanBaseUrl = addon.baseUrl.trimEnd('/')
        val queryStart = cleanBaseUrl.indexOf('?')
        val basePath = if (queryStart >= 0) cleanBaseUrl.substring(0, queryStart).trimEnd('/') else cleanBaseUrl
        val baseQuery = if (queryStart >= 0) cleanBaseUrl.substring(queryStart) else ""
        val encodedType = encodePathSegment(type)
        val encodedMetaId = encodePathSegment(metaId)
        val metaUrl = "$basePath/meta/$encodedType/$encodedMetaId.json$baseQuery"
        Log.d(TAG, "Fetching inline streams via meta type=$type metaId=$metaId videoId=$videoId url=${metaUrl.redactLinksForLog()}")
        return try {
            when (val result = safeAddonApiCall(context) { api.getMeta(metaUrl) }) {
                is NetworkResult.Success -> {
                    val metaDto = result.data.meta ?: return emptyList()
                    val matchingVideo = metaDto.videos?.firstOrNull { it.id == videoId }
                    val streams = matchingVideo?.streams
                        ?.mapNotNull { it.toDomain(addon.displayName, addon.logo) }
                        ?: emptyList()
                    Log.d(TAG, "Inline streams from meta: addon=${addon.displayName} videoId=$videoId found=${streams.size}")
                    streams
                }
                else -> emptyList()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Failed to fetch inline streams from meta for ${addon.displayName}: ${e.message?.redactLinksForLog()}")
            emptyList()
        }
    }

    private fun buildMissingStreamFailure(addon: Addon): StreamAttemptFailure {
        return StreamAttemptFailure(
            addonName = addon.displayName,
            kind = StreamFailureKind.MISSING,
            detail = context.getString(com.nuvio.tv.R.string.stream_error_detail_no_streams_for_id)
        )
    }

    private fun buildAddonFailure(addon: Addon, error: NetworkResult.Error): StreamAttemptFailure {
        if (error.code == 404 || error.message.equals("Not Found", ignoreCase = true)) {
            return buildMissingStreamFailure(addon)
        }
        val normalizedReason = when {
            error.message.contains("Unable to resolve host", ignoreCase = true) ->
                context.getString(com.nuvio.tv.R.string.stream_error_detail_addon_unreachable)
            error.message.contains("Failed to connect", ignoreCase = true) ->
                context.getString(com.nuvio.tv.R.string.stream_error_detail_addon_connection_failed)
            error.message.contains("timeout", ignoreCase = true) ->
                context.getString(com.nuvio.tv.R.string.stream_error_detail_addon_timeout)
            error.message.contains("CLEARTEXT communication", ignoreCase = true) ->
                context.getString(com.nuvio.tv.R.string.stream_error_detail_addon_cleartext_blocked)
            error.message.isBlank() ->
                context.getString(com.nuvio.tv.R.string.stream_error_detail_addon_request_failed)
            else -> error.message.replaceFirstChar { char ->
                if (char.isLowerCase()) char.titlecase() else char.toString()
            }
        }
        val httpSuffix = error.code?.let { " (HTTP $it)" } ?: ""
        return StreamAttemptFailure(
            addonName = addon.displayName,
            kind = StreamFailureKind.REQUEST_FAILED,
            detail = "$normalizedReason$httpSuffix"
        )
    }

    private fun buildAggregateFailureMessage(
        type: String,
        id: String,
        attemptedAddonNames: List<String>,
        failures: List<StreamAttemptFailure>
    ): String? {
        if (attemptedAddonNames.isEmpty()) {
            return context.getString(R.string.error_stream_no_supported_addon, type)
        }

        val triedAddons = attemptedAddonNames.joinToString(", ")
        val missingOnly = failures.isNotEmpty() && failures.all { it.kind == StreamFailureKind.MISSING }
        if (failures.isEmpty() || missingOnly) {
            return context.getString(R.string.error_stream_tried_none, triedAddons, id, type)
        }

        val issueSummary = failures
            .filter { it.kind == StreamFailureKind.REQUEST_FAILED }
            .distinctBy { it.addonName to it.detail }
            .take(3)
            .joinToString("; ") { "${it.addonName}: ${it.detail}" }

        return if (issueSummary.isBlank()) {
            context.getString(R.string.error_stream_tried_generic, triedAddons, id, type)
        } else {
            context.getString(R.string.error_stream_tried_issues, triedAddons, id, type, issueSummary)
        }
    }

    private fun encodePathSegment(value: String): String {
        return URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}

/**
 * One source answering with thousands of streams for a title costs every later step (matching, sorting, drawing) and
 * the memory to hold them twice, for entries nobody scrolls to. Sources list their best first, so the head is kept.
 */
internal const val MAX_STREAMS_PER_SOURCE = 300

internal fun <T> capStreamsPerSource(streams: List<T>, limit: Int = MAX_STREAMS_PER_SOURCE): List<T> =
    if (streams.size > limit) streams.subList(0, limit).toList() else streams
