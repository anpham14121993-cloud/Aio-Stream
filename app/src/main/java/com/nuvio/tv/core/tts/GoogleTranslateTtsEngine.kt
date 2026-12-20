package com.nuvio.tv.core.tts

import android.content.Context
import com.nuvio.tv.core.network.IPv4FirstDns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Online Google Translate TTS fetcher (`Ll02` / `Lk02` parity).
 * Splits long Vietnamese text into <=190-char whitespace chunks, fetches MP3 segments with
 * coroutine-cancellable OkHttp calls & striped deduplication, and maintains a bounded disk cache
 * for smooth rolling ("cuốn chiếu") prefetching.
 */
class GoogleTranslateTtsEngine(private val context: Context) {
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(IPv4FirstDns())
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(5, 60, TimeUnit.SECONDS))
            .followRedirects(true)
            .build()
    }

    private val cacheDir: File by lazy {
        File(context.cacheDir, "tts_cache").apply { mkdirs() }
    }

    private val stripedLocks = Array(32) { Mutex() }
    private val writeCounter = AtomicInteger(0)

    private sealed interface FetchOutcome {
        data class Success(val bytes: ByteArray) : FetchOutcome
        data class HttpError(val code: Int) : FetchOutcome
        data class NetworkError(val error: IOException) : FetchOutcome
        data object InvalidPayload : FetchOutcome
    }

    suspend fun synthesizeToMp3(
        text: String,
        targetCacheKey: String? = null
    ): File? = withContext(Dispatchers.IO) {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return@withContext null

        val segments = buildSpeechSegments(cleanText)
        if (segments.isEmpty()) return@withContext null

        if (segments.size > 1) {
            val phrased = synthesizeSegmentsWithPauses(segments, cleanText, targetCacheKey)
            if (phrased != null) return@withContext phrased
        }

        val speechText = segments.first().text
        val key = targetCacheKey ?: buildSegmentCacheKey(segments)
        val outFile = File(cacheDir, "gt_$key.mp3")
        if (outFile.exists() && outFile.length() > 256L) {
            runCatching { outFile.setLastModified(System.currentTimeMillis()) }
            return@withContext outFile
        }

        val lock = stripedLocks[(key.hashCode() and 0x7FFF_FFFF) % stripedLocks.size]
        lock.withLock {
            currentCoroutineContext().ensureActive()
            if (outFile.exists() && outFile.length() > 256L) {
                runCatching { outFile.setLastModified(System.currentTimeMillis()) }
                return@withLock outFile
            }

            val chunks = splitIntoChunks(speechText, MAX_CHUNK_CHARS)
            if (chunks.isEmpty()) return@withLock null

            val mergedAudio = ByteArrayOutputStream(chunks.size * 8192)
            if (chunks.size == 1) {
                val bytes = fetchChunkWithRetry(chunks[0]) ?: return@withLock null
                mergedAudio.write(bytes)
            } else {
                val fetchedChunks = coroutineScope {
                    chunks.map { chunk ->
                        async { fetchChunkWithRetry(chunk) }
                    }.awaitAll()
                }
                for (bytes in fetchedChunks) {
                    if (bytes == null) return@withLock null
                    mergedAudio.write(bytes)
                }
            }

            val payload = mergedAudio.toByteArray()
            if (payload.size <= 128) return@withLock null

            val tmpFile = File(cacheDir, "gt_$key.mp3.tmp")
            try {
                FileOutputStream(tmpFile).use { fos ->
                    fos.write(payload)
                }
                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.delete()
                    return@withLock null
                }
                if (writeCounter.incrementAndGet() % PRUNE_INTERVAL_WRITES == 0) {
                    pruneDiskCacheLocked()
                }
                outFile
            } catch (ce: CancellationException) {
                tmpFile.delete()
                throw ce
            } catch (_: Throwable) {
                tmpFile.delete()
                null
            }
        }
    }

    private suspend fun synthesizeSegmentsWithPauses(
        segments: List<SpeechSegment>,
        seedKey: String,
        targetCacheKey: String?
    ): File? {
        val cacheKey = targetCacheKey ?: buildSegmentCacheKey(segments)
        val outWav = File(cacheDir, "gt_phrased_$cacheKey.wav")
        if (outWav.exists() && outWav.length() > 256L) {
            runCatching { outWav.setLastModified(System.currentTimeMillis()) }
            return outWav
        }

        val lock = stripedLocks[(cacheKey.hashCode() and 0x7FFF_FFFF) % stripedLocks.size]
        return lock.withLock {
            currentCoroutineContext().ensureActive()
            if (outWav.exists() && outWav.length() > 256L) {
                runCatching { outWav.setLastModified(System.currentTimeMillis()) }
                return@withLock outWav
            }

            val segFiles = coroutineScope {
                segments.map { seg ->
                    async { fetchOrCacheRawSegmentMp3(seg.text) }
                }.awaitAll()
            }
            if (segFiles.any { it == null }) return@withLock null

            val decodedSegments = ArrayList<FloatArray>(segments.size)
            var sampleRate = 24_000
            for (i in segFiles.indices) {
                val decoded = TtsWavPcmHelper.decodeCompressedAudioToMonoFloat(segFiles[i]!!)
                    ?: return@withLock null
                if (i == 0) {
                    sampleRate = decoded.second
                }
                val pcm = if (kotlin.math.abs(segments[i].speedFactor - 1.0f) > 0.005f) {
                    WsolaTimeStretcher.timeStretch(decoded.first, decoded.second, segments[i].speedFactor)
                } else {
                    decoded.first
                }
                decodedSegments.add(pcm)
            }

            val pausesMs = ArrayList<Int>(maxOf(0, segments.size - 1))
            for (i in 0 until segments.lastIndex) {
                pausesMs.add(
                    TtsAudioPostProcessor.computePauseDurationMs(
                        delimiter = segments[i].delimiterAfter,
                        seedKey = seedKey,
                        segmentIndex = i
                    )
                )
            }

            val assembled = TtsAudioPostProcessor.joinSegmentsWithPauses(
                segments = decodedSegments,
                pausesMs = pausesMs,
                sampleRate = sampleRate
            )
            if (assembled.isEmpty()) return@withLock null
            val ok = TtsAudioPostProcessor.writeNormalizedWav(
                samples = assembled,
                sampleRate = sampleRate,
                ttsVolumePercent = 100,
                outFile = outWav
            )
            if (ok) {
                if (writeCounter.incrementAndGet() % PRUNE_INTERVAL_WRITES == 0) {
                    pruneDiskCacheLocked()
                }
                outWav
            } else {
                null
            }
        }
    }

    private suspend fun fetchOrCacheRawSegmentMp3(segmentText: String): File? {
        val clean = segmentText.trim()
        if (clean.isEmpty()) return null
        val key = sha256Short("gt_seg|$clean")
        val segFile = File(cacheDir, "gt_seg_$key.mp3")
        if (segFile.exists() && segFile.length() > 128L) {
            runCatching { segFile.setLastModified(System.currentTimeMillis()) }
            return segFile
        }
        val bytes = fetchChunkWithRetry(clean) ?: return null
        if (bytes.size <= 128) return null
        val tmpFile = File(cacheDir, "gt_seg_$key.mp3.tmp")
        return try {
            FileOutputStream(tmpFile).use { fos -> fos.write(bytes) }
            if (segFile.exists()) segFile.delete()
            if (!tmpFile.renameTo(segFile)) {
                tmpFile.delete()
                return null
            }
            segFile
        } catch (ce: CancellationException) {
            tmpFile.delete()
            throw ce
        } catch (_: Throwable) {
            tmpFile.delete()
            null
        }
    }

    private suspend fun fetchChunkWithRetry(chunk: String): ByteArray? {
        val encoded = URLEncoder.encode(chunk, "UTF-8")
        val url = "https://translate.google.com/translate_tts?ie=UTF-8&tl=vi&client=tw-ob&q=$encoded"
        for (attempt in 0..MAX_TRANSIENT_RETRIES) {
            currentCoroutineContext().ensureActive()
            when (val outcome = executeGetBytes(url)) {
                is FetchOutcome.Success -> return outcome.bytes
                is FetchOutcome.HttpError -> {
                    // Back off in coordinator on 429/4xx; only retry 5xx once briefly.
                    if (outcome.code in 500..599 && attempt < MAX_TRANSIENT_RETRIES) {
                        delay(RETRY_DELAY_MS)
                        continue
                    }
                    return null
                }
                is FetchOutcome.NetworkError -> {
                    if (attempt < MAX_TRANSIENT_RETRIES) {
                        delay(RETRY_DELAY_MS)
                        continue
                    }
                    return null
                }
                FetchOutcome.InvalidPayload -> return null
            }
        }
        return null
    }

    private suspend fun executeGetBytes(url: String): FetchOutcome = suspendCancellableCoroutine { cont ->
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "audio/mpeg, audio/*;q=0.9, */*;q=0.8")
            .build()

        val call = httpClient.newCall(request)
        cont.invokeOnCancellation { call.cancel() }

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!cont.isCompleted) {
                    cont.resume(FetchOutcome.NetworkError(e))
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        if (!cont.isCompleted) {
                            cont.resume(FetchOutcome.HttpError(resp.code))
                        }
                        return
                    }
                    val contentType = resp.header("Content-Type")?.lowercase().orEmpty()
                    if (contentType.startsWith("text/")) {
                        if (!cont.isCompleted) {
                            cont.resume(FetchOutcome.InvalidPayload)
                        }
                        return
                    }
                    val bytes = runCatching { resp.body?.bytes() }.getOrNull()
                    if (bytes == null || bytes.isEmpty()) {
                        if (!cont.isCompleted) {
                            cont.resume(FetchOutcome.InvalidPayload)
                        }
                        return
                    }
                    // Guard against accidental HTML consent/error page instead of MP3/MPEG stream
                    val sniffHead = bytes.take(16).toByteArray().decodeToString().trimStart().lowercase()
                    if (sniffHead.startsWith("<html") || sniffHead.startsWith("<!doctype")) {
                        if (!cont.isCompleted) {
                            cont.resume(FetchOutcome.InvalidPayload)
                        }
                        return
                    }
                    if (!cont.isCompleted) {
                        cont.resume(FetchOutcome.Success(bytes))
                    }
                }
            }
        })
    }

    private fun pruneDiskCacheLocked() {
        runCatching {
            val now = System.currentTimeMillis()
            val files = cacheDir.listFiles() ?: return
            val mp3Files = ArrayList<File>()
            var totalBytes = 0L
            for (file in files) {
                if (file.name.endsWith(".tmp")) {
                    if (now - file.lastModified() > 60_000L) {
                        file.delete()
                    }
                } else if (file.name.startsWith("gt_") &&
                    (file.name.endsWith(".mp3") || file.name.endsWith(".wav"))
                ) {
                    mp3Files.add(file)
                    totalBytes += file.length()
                }
            }
            if (mp3Files.size <= MAX_CACHED_FILES && totalBytes <= MAX_CACHE_BYTES) return

            mp3Files.sortBy { it.lastModified() }
            var remainingCount = mp3Files.size
            var remainingBytes = totalBytes
            val targetCount = (MAX_CACHED_FILES * 3) / 4
            val targetBytes = (MAX_CACHE_BYTES * 3L) / 4L
            for (file in mp3Files) {
                if (remainingCount <= targetCount && remainingBytes <= targetBytes) break
                val len = file.length()
                if (file.delete()) {
                    remainingCount--
                    remainingBytes -= len
                }
            }
        }
    }

    internal fun splitIntoChunks(text: String, maxChars: Int): List<String> {
        val clean = WHITESPACE_REGEX.replace(text.trim(), " ")
        if (clean.isEmpty()) return emptyList()
        if (clean.length <= maxChars) return listOf(clean)

        val chunks = ArrayList<String>()
        var start = 0
        while (start < clean.length) {
            while (start < clean.length && clean[start].isWhitespace()) start++
            if (start >= clean.length) break

            val maxEnd = minOf(start + maxChars, clean.length)
            if (maxEnd == clean.length) {
                val tail = clean.substring(start).trim()
                if (tail.isNotEmpty()) chunks.add(tail)
                break
            }

            val minPreferred = start + maxChars / 2
            var splitAt = -1
            for (idx in maxEnd downTo minPreferred) {
                val ch = clean[idx - 1]
                if (ch == '.' || ch == '!' || ch == '?' || ch == ';') {
                    splitAt = idx
                    break
                }
            }
            if (splitAt < 0) {
                for (idx in maxEnd downTo minPreferred) {
                    if (clean[idx - 1] == ',') {
                        splitAt = idx
                        break
                    }
                }
            }
            if (splitAt < 0) {
                for (idx in maxEnd downTo start + 1) {
                    if (clean[idx - 1].isWhitespace()) {
                        splitAt = idx
                        break
                    }
                }
            }
            if (splitAt <= start) {
                splitAt = maxEnd
            }
            val part = clean.substring(start, splitAt).trim()
            if (part.isNotEmpty()) chunks.add(part)
            start = splitAt
        }
        return chunks
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        val hex = CharArray(24)
        for (i in 0 until 12) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = HEX_CHARS[v ushr 4]
            hex[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(hex)
    }

    companion object {
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val CLAUSE_CONJUNCTIONS_TWO_WORD = setOf(
            "nhưng mà",
            "tuy nhiên",
            "bởi vì",
            "vì vậy",
            "cho nên",
            "nếu như",
            "mặc dù",
            "trước khi",
            "sau khi",
            "trong khi",
            "hay là",
            "hoặc là",
            "thế nhưng",
            "hóa ra",
            "thật ra",
            "dù sao",
            "thế nên",
            "vì thế"
        )
        private val CLAUSE_CONJUNCTIONS_ONE_WORD = setOf("nhưng")
        private val LIGHT_CLAUSE_MARKERS = setOf(
            "mà", "thì", "để", "khi", "nếu", "vì", "nên", "và", "rồi"
        )
        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
        )
        private const val MAX_CHUNK_CHARS = 190
        internal const val GOOGLE_MAX_REQUEST_CHARS = 195
        internal const val LONG_SENTENCE_COMMA_SPLIT_MIN_CHARS = 55
        internal const val FIRST_PHRASE_SPEED_MULTIPLIER = 1.02f
        internal const val LAST_PHRASE_SPEED_MULTIPLIER = 0.98f
        private const val PHRASE_CACHE_VERSION = "gt3_comma_pace"
        private const val MAX_TRANSIENT_RETRIES = 1
        private const val RETRY_DELAY_MS = 250L
        private const val PRUNE_INTERVAL_WRITES = 30
        private const val MAX_CACHED_FILES = 300
        private const val MAX_CACHE_BYTES = 24L * 1024L * 1024L
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        internal data class SpeechSegment(
            val text: String,
            val delimiterAfter: TtsAudioPostProcessor.PauseDelimiter,
            val speedFactor: Float = 1.0f
        )

        internal fun buildSegmentCacheKey(segments: List<SpeechSegment>): String {
            val payload = segments.joinToString("|") {
                "${it.text}@${it.delimiterAfter.name}@${it.speedFactor}"
            }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$PHRASE_CACHE_VERSION|$payload".toByteArray())
            val hex = CharArray(24)
            for (i in 0 until 12) {
                val v = digest[i].toInt() and 0xFF
                hex[i * 2] = HEX_CHARS[v ushr 4]
                hex[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(hex)
        }

        /**
         * Splits text into natural speakable segments for Google TTS:
         * 1. Splits on ellipses (`...`), subtitle newlines (`\n`), and sentence breaks (`.`, `!`, `?`, `;`).
         * 2. For long clauses (>= [LONG_SENTENCE_COMMA_SPLIT_MIN_CHARS]), splits further at commas
         *    so each phrase is synthesized cleanly with ~200 ms (±15%) silence gaps.
         * 3. Ensures every request is <= [GOOGLE_MAX_REQUEST_CHARS] (splitting at nearest whitespace).
         * 4. When >= 2 segments exist, paces the first segment slightly faster (+2%) and the last
         *    segment slightly slower (-2%) via pitch-preserving WSOLA time-stretch.
         */
        internal fun buildSpeechSegments(text: String): List<SpeechSegment> {
            val baseSegments = segmentByPunctuation(text)
            if (baseSegments.isEmpty()) return emptyList()

            val expanded = ArrayList<SpeechSegment>(baseSegments.size + 2)
            for (base in baseSegments) {
                val phrased = prepareForNaturalSpeech(base.text)
                if (phrased.isEmpty()) continue

                val clauseParts = if (phrased.length >= LONG_SENTENCE_COMMA_SPLIT_MIN_CHARS && ',' in phrased) {
                    phrased.split(',')
                        .map { it.trim() }
                        .filter { it.any { ch -> ch.isLetterOrDigit() } }
                } else {
                    listOf(phrased)
                }

                for (cIdx in clauseParts.indices) {
                    val isLastClause = cIdx == clauseParts.lastIndex
                    val clauseDelim = if (isLastClause) {
                        base.delimiterAfter
                    } else {
                        TtsAudioPostProcessor.PauseDelimiter.COMMA
                    }
                    val subChunks = splitSegmentByWhitespace(clauseParts[cIdx], GOOGLE_MAX_REQUEST_CHARS)
                    for (sIdx in subChunks.indices) {
                        val isLastSub = sIdx == subChunks.lastIndex
                        expanded.add(
                            SpeechSegment(
                                text = subChunks[sIdx],
                                delimiterAfter = if (isLastSub) clauseDelim else TtsAudioPostProcessor.PauseDelimiter.NONE,
                                speedFactor = 1.0f
                            )
                        )
                    }
                }
            }

            if (expanded.isEmpty()) return emptyList()
            val lastIdx = expanded.lastIndex
            expanded[lastIdx] = expanded[lastIdx].copy(delimiterAfter = TtsAudioPostProcessor.PauseDelimiter.NONE)
            if (expanded.size >= 2) {
                expanded[0] = expanded[0].copy(speedFactor = FIRST_PHRASE_SPEED_MULTIPLIER)
                expanded[lastIdx] = expanded[lastIdx].copy(speedFactor = LAST_PHRASE_SPEED_MULTIPLIER)
            }
            return expanded
        }

        private fun splitSegmentByWhitespace(text: String, maxChars: Int): List<String> {
            val clean = WHITESPACE_REGEX.replace(text.trim(), " ")
            if (clean.isEmpty()) return emptyList()
            if (clean.length <= maxChars) return listOf(clean)

            val parts = ArrayList<String>(clean.length / maxChars + 1)
            var start = 0
            while (start < clean.length) {
                while (start < clean.length && clean[start].isWhitespace()) start++
                if (start >= clean.length) break
                val maxEnd = minOf(start + maxChars, clean.length)
                if (maxEnd == clean.length) {
                    val tail = clean.substring(start).trim()
                    if (tail.isNotEmpty()) parts.add(tail)
                    break
                }
                var splitAt = -1
                for (i in maxEnd downTo start + 1) {
                    if (clean[i - 1].isWhitespace()) {
                        splitAt = i
                        break
                    }
                }
                if (splitAt <= start) splitAt = maxEnd
                val chunk = clean.substring(start, splitAt).trim()
                if (chunk.isNotEmpty()) parts.add(chunk)
                start = splitAt
            }
            return parts
        }

        /**
         * Splits text on ellipses (`...` / `…`), subtitle newlines (`\n`), and sentence breaks
         * (`.`, `!`, `?`, `;`) so exact silence gaps can be inserted between decoded audio segments.
         */
        internal fun segmentByPunctuation(text: String): List<SpeechSegment> {
            val normalized = text.replace('\r', '\n').replace("…", "...").trim()
            if (normalized.isEmpty()) return emptyList()

            val segments = ArrayList<SpeechSegment>(4)
            val buf = StringBuilder(normalized.length)

            fun flush(delim: TtsAudioPostProcessor.PauseDelimiter) {
                val part = WHITESPACE_REGEX.replace(buf.toString(), " ").trim()
                buf.setLength(0)
                if (part.any { it.isLetterOrDigit() }) {
                    segments.add(SpeechSegment(part, delim))
                } else if (segments.isNotEmpty() && delim.baseMs > segments[segments.lastIndex].delimiterAfter.baseMs) {
                    val last = segments.lastIndex
                    segments[last] = segments[last].copy(delimiterAfter = delim)
                }
            }

            var i = 0
            while (i < normalized.length) {
                val ch = normalized[i]
                when {
                    ch == '.' && i + 2 < normalized.length && normalized[i + 1] == '.' && normalized[i + 2] == '.' -> {
                        flush(TtsAudioPostProcessor.PauseDelimiter.ELLIPSIS)
                        i += 3
                        continue
                    }
                    ch == '\n' -> {
                        flush(TtsAudioPostProcessor.PauseDelimiter.NEWLINE)
                    }
                    ch == '.' || ch == '!' || ch == '?' || ch == ';' -> {
                        buf.append(ch)
                        flush(TtsAudioPostProcessor.PauseDelimiter.PERIOD)
                    }
                    else -> buf.append(ch)
                }
                i++
            }
            flush(TtsAudioPostProcessor.PauseDelimiter.NONE)
            if (segments.isNotEmpty()) {
                val last = segments.lastIndex
                segments[last] = segments[last].copy(delimiterAfter = TtsAudioPostProcessor.PauseDelimiter.NONE)
            }
            return segments
        }

        internal fun prepareForNaturalSpeech(text: String): String {
            val raw = text.trim()
            if (raw.isEmpty()) return ""

            var cleaned = raw
                .replace(" , ", ", ")
                .replace(" . ", ". ")
                .replace(" ! ", "! ")
                .replace(" ? ", "? ")
                .replace(" ; ", "; ")
                .replace(" : ", ": ")
                .replace(" ,", ",")
                .replace(" .", ".")
                .replace(" !", "!")
                .replace(" ?", "?")
            while (", ," in cleaned || ",," in cleaned) {
                cleaned = cleaned.replace(", ,", ",").replace(",,", ",")
            }
            cleaned = WHITESPACE_REGEX.replace(cleaned, " ").trim()
            if (cleaned.isEmpty()) return ""

            // Split into text spans while preserving existing punctuation delimiters.
            val out = StringBuilder(cleaned.length + 16)
            var spanStart = 0
            var i = 0
            while (i <= cleaned.length) {
                val atEnd = i == cleaned.length
                val ch = if (!atEnd) cleaned[i] else '\u0000'
                val isDelim = ch == '.' || ch == ',' || ch == ';' || ch == ':' || ch == '!' || ch == '?'
                if (atEnd || isDelim) {
                    val span = cleaned.substring(spanStart, i).trim()
                    if (span.isNotEmpty()) {
                        if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
                        out.append(insertNaturalClauseCommas(span))
                    }
                    if (isDelim) {
                        out.append(ch)
                    }
                    spanStart = i + 1
                }
                i++
            }
            return WHITESPACE_REGEX.replace(out.toString(), " ").trim()
        }

        private fun insertNaturalClauseCommas(span: String): String {
            val words = span.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
            if (words.size < 9) return span

            val lowerWords = words.map { it.lowercase() }
            val result = ArrayList<String>(words.size + 4)
            var segStart = 0

            while (segStart < words.size) {
                val remaining = words.size - segStart
                if (remaining < 9) {
                    for (k in segStart until words.size) result.add(words[k])
                    break
                }

                var splitIdx = -1
                val searchFrom = segStart + 3
                val searchTo = words.size - 3
                for (idx in searchFrom until searchTo) {
                    val w1 = lowerWords[idx]
                    val w2 = if (idx + 1 < words.size) "$w1 ${lowerWords[idx + 1]}" else ""
                    val matchesTwoWord = w2 in CLAUSE_CONJUNCTIONS_TWO_WORD
                    val matchesOneWord = w1 in CLAUSE_CONJUNCTIONS_ONE_WORD
                    if (matchesTwoWord || matchesOneWord) {
                        splitIdx = idx
                        break
                    }
                }

                if (splitIdx < 0 && remaining >= 14) {
                    val midLow = segStart + ((remaining * 35) / 100).coerceAtLeast(3)
                    val midHigh = (segStart + ((remaining * 70) / 100)).coerceAtMost(words.size - 3)
                    for (idx in midLow..midHigh) {
                        if (lowerWords[idx] in LIGHT_CLAUSE_MARKERS) {
                            splitIdx = idx
                            break
                        }
                    }
                    if (splitIdx < 0) {
                        splitIdx = segStart + remaining / 2
                    }
                }

                if (splitIdx > segStart) {
                    for (k in segStart until splitIdx) {
                        result.add(words[k])
                    }
                    val lastIdx = result.lastIndex
                    if (lastIdx >= 0 && !result[lastIdx].endsWith(',')) {
                        result[lastIdx] = "${result[lastIdx]},"
                    }
                    segStart = splitIdx
                } else {
                    for (k in segStart until words.size) result.add(words[k])
                    break
                }
            }

            return result.joinToString(" ")
        }
    }
}
