package com.sysadmindoc.alarmclock.data.news

import android.content.Context
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.local.NewsSourceDao
import com.sysadmindoc.alarmclock.data.local.entity.NewsSource
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NewsSourceRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: NewsSourceDao,
    private val preferencesManager: PreferencesManager
) {
    fun observeAll(): Flow<List<NewsSource>> = dao.observeAll()

    suspend fun getAll(): List<NewsSource> = dao.getAll()

    suspend fun getById(id: Long): NewsSource? = dao.getById(id)

    suspend fun insert(source: NewsSource): Long = dao.append(source)

    suspend fun update(source: NewsSource) = dao.update(source)

    /** The list in the database decides what exists; the selection follows it. Safe to repeat. */
    suspend fun delete(source: NewsSource) {
        dao.delete(source)
        reconcileActive()
    }

    /** The selection is kept in another store and can lag behind when the app ends between the two writes. */
    private suspend fun reconcileActive() {
        val active = preferencesManager.getCurrentSettings().newsActiveSourceId ?: return
        val sources = dao.getAll()
        if (sources.any { it.id == active }) return
        preferencesManager.update { if (it.newsActiveSourceId == active) it.copy(newsActiveSourceId = sources.firstOrNull()?.id) else it }
    }

    /**
     * v1.11.2 (ALA-5): Seed the news_sources table on first launch and
     * handle migration from the old single-URL preference.
     */
    suspend fun seedIfNeeded() {
        val settings = preferencesManager.getCurrentSettings()
        if (settings.newsSourcesSeeded) return reconcileActive()

        // v1.11.3 (ALA-5): Fixed seed set (Top, World, Tech, BBC, NPR, HN)
        // regardless of locale. User data is persistent; locale only drives
        // UI labels elsewhere.
        val initialSources = listOf(
            NewsSource(name = "Top", feedUrl = DEFAULT_URL, sortOrder = 1),
            NewsSource(name = "World", feedUrl = "https://news.google.com/rss/headlines/section/topic/WORLD?hl=en-US&gl=US&ceid=US:en", sortOrder = 2),
            NewsSource(name = "Tech", feedUrl = "https://news.google.com/rss/headlines/section/topic/TECHNOLOGY?hl=en-US&gl=US&ceid=US:en", sortOrder = 3),
            NewsSource(name = "BBC", feedUrl = "https://feeds.bbci.co.uk/news/rss.xml", sortOrder = 4),
            NewsSource(name = "NPR", feedUrl = "https://feeds.npr.org/1001/rss.xml", sortOrder = 5),
            NewsSource(name = "Hacker News", feedUrl = "https://hnrss.org/frontpage", sortOrder = 6)
        )

        // The flag is written last, in another store. Until it is there this runs again and must find its own rows.
        val oldUrl = settings.newsFeedUrl.trim()
        val custom = oldUrl.takeIf { it.isNotEmpty() && it != DEFAULT_URL }
            ?.let { NewsSource(name = context.getString(R.string.news_custom_feed), feedUrl = it, sortOrder = 0) }
        dao.seed(initialSources, custom)

        val all = dao.getAll()
        preferencesManager.update { current ->
            val active = all.firstOrNull { it.id == current.newsActiveSourceId } ?: all.firstOrNull { it.feedKey == oldUrl } ?: all.firstOrNull()
            current.copy(newsActiveSourceId = active?.id, newsSourcesSeeded = true)
        }
    }

    private companion object {
        const val DEFAULT_URL = "https://news.google.com/rss?hl=en-US&gl=US&ceid=US:en"
    }
}
