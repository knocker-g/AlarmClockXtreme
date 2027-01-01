package com.sysadmindoc.alarmclock.data.local

import androidx.room.*
import com.sysadmindoc.alarmclock.data.local.entity.NewsSource
import kotlinx.coroutines.flow.Flow

@Dao
interface NewsSourceDao {
    @Query("SELECT * FROM news_sources ORDER BY sortOrder ASC")
    fun observeAll(): Flow<List<NewsSource>>

    @Query("SELECT * FROM news_sources ORDER BY sortOrder ASC")
    suspend fun getAll(): List<NewsSource>

    @Query("SELECT * FROM news_sources WHERE id = :id")
    suspend fun getById(id: Long): NewsSource?

    @Query("SELECT MAX(sortOrder) FROM news_sources")
    suspend fun getMaxSortOrder(): Int?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(source: NewsSource): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(sources: List<NewsSource>)

    @Update
    suspend fun update(source: NewsSource)

    @Delete
    suspend fun delete(source: NewsSource)

    @Query("SELECT COUNT(*) FROM news_sources")
    suspend fun count(): Int

    /** Adds [source] as the last one. */
    @Transaction
    suspend fun append(source: NewsSource): Long = insert(source.copy(id = 0, sortOrder = (getMaxSortOrder() ?: 0) + 1))

    /**
     * Adds those of [sources] whose address is not there yet, in their order, behind everything else. What is already there
     * is not touched. All of them or none. Returns how many were added.
     */
    @Transaction
    suspend fun appendMissing(sources: List<NewsSource>): Int {
        val known = getAll().mapTo(mutableSetOf()) { it.feedKey }
        val last = getMaxSortOrder() ?: 0
        val missing = sources.filter { known.add(it.feedKey) }.mapIndexed { i, source -> source.copy(id = 0, sortOrder = last + 1 + i) }
        insertAll(missing)
        return missing.size
    }

    /** The first sources of a new installation. [custom] is the address of an older version and stands in front. Safe to repeat. */
    @Transaction
    suspend fun seed(defaults: List<NewsSource>, custom: NewsSource?) {
        appendMissing(defaults)
        val all = getAll()
        if (custom != null && all.none { it.feedKey == custom.feedKey }) {
            insert(custom.copy(id = 0, sortOrder = (all.minOfOrNull { it.sortOrder } ?: 1) - 1))
        }
    }
}
