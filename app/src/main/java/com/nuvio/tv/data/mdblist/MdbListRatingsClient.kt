package com.nuvio.tv.data.mdblist

import com.nuvio.tv.data.remote.api.MDBListApi
import com.nuvio.tv.data.remote.dto.mdblist.MDBListMediaRequestDto
import com.nuvio.tv.data.remote.dto.mdblist.MDBListMediaResponseDto
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import retrofit2.Response

sealed interface MdbListRatingsCredential {
    data class ApiKey(val value: String) : MdbListRatingsCredential {
        override fun toString(): String = "ApiKey()"
    }
}

@Singleton
class MdbListRatingsClient @Inject constructor(
    private val api: MDBListApi
) {
    fun credential(apiKey: String): MdbListRatingsCredential? =
        apiKey.trim().ifEmpty { com.nuvio.tv.BuildConfig.MDBLIST_API_KEY.trim() }
            .takeIf { it.isNotEmpty() }
            ?.let(MdbListRatingsCredential::ApiKey)

    suspend fun getMedia(
        mediaProvider: String,
        mediaType: String,
        mediaId: String,
        credential: MdbListRatingsCredential
    ): MDBListMediaResponseDto? = when (credential) {
        is MdbListRatingsCredential.ApiKey ->
            api.getMedia(mediaProvider, mediaType, mediaId, credential.value).bodyOrThrow()
    }

    suspend fun getMediaBatch(
        mediaProvider: String,
        mediaType: String,
        mediaIds: List<String>,
        credential: MdbListRatingsCredential
    ): List<MDBListMediaResponseDto>? {
        val body = MDBListMediaRequestDto(mediaIds)
        return when (credential) {
            is MdbListRatingsCredential.ApiKey ->
                api.getMediaBatch(mediaProvider, mediaType, credential.value, body).bodyOrThrow()
        }
    }

    private fun <T> Response<T>.bodyOrThrow(): T? {
        if (!isSuccessful) throw IOException("MDBList HTTP ${code()}")
        return body()
    }
}
