package com.nuvio.tv.domain.repository

import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.LibraryEntryInput
import kotlinx.coroutines.flow.Flow

interface LibraryRepository {
    val isSyncing: Flow<Boolean>
    val libraryItems: Flow<List<LibraryEntry>>

    fun isInLibrary(itemId: String, itemType: String): Flow<Boolean>
    fun isInWatchlist(itemId: String, itemType: String): Flow<Boolean>

    suspend fun toggleDefault(item: LibraryEntryInput): Boolean
}
