package com.sysadmindoc.alarmclock.data.news

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.NewsSourceDao
import com.sysadmindoc.alarmclock.data.local.entity.NewsSource
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import io.mockk.coEvery
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** KNO-112, on a real database. The settings live in another store, so each write of theirs can be the one that is lost. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class NewsSourceRepositoryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AlarmDatabase
    private val dao get() = db.newsSourceDao()
    private var stored = AppSettings(newsFeedUrl = DEFAULT)
    private var settingsFail = false
    private val preferences = mockk<PreferencesManager> {
        coEvery { getCurrentSettings() } answers { stored }
        coEvery { update(any()) } answers {
            if (settingsFail) throw IOException("the process ended here")
            stored = firstArg<(AppSettings) -> AppSettings>()(stored)
        }
    }

    private fun repository(with: NewsSourceDao = dao) = NewsSourceRepository(context, with, preferences)
    private suspend fun urls() = dao.getAll().map { it.feedUrl }
    private fun source(name: String, url: String, order: Int = 0) = NewsSource(name = name, feedUrl = url, sortOrder = order)

    /** The settings are not written, as when the process ends between the two stores. */
    private suspend fun interrupted(block: suspend () -> Unit) {
        settingsFail = true
        assertTrue(runCatching { block() }.exceptionOrNull() is IOException)
        settingsFail = false
    }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `seedIfNeeded does nothing if already seeded`() = runBlocking {
        stored = stored.copy(newsSourcesSeeded = true)
        repository().seedIfNeeded()
        assertEquals(0, dao.count())
    }

    @Test
    fun `seedIfNeeded inserts fixed 6 defaults regardless of locale`() = runBlocking {
        repository().seedIfNeeded()
        val all = dao.getAll()
        assertEquals(listOf("Top", "World", "Tech", "BBC", "NPR", "Hacker News"), all.map { it.name })
        assertEquals(all.first().id, stored.newsActiveSourceId)
        assertTrue(stored.newsSourcesSeeded)
    }

    @Test
    fun `seedIfNeeded migrates unknown old URL as Custom source`() = runBlocking {
        stored = stored.copy(newsFeedUrl = CUSTOM)
        repository().seedIfNeeded()
        val custom = dao.getAll().single { it.feedUrl == CUSTOM }
        assertEquals(context.getString(R.string.news_custom_feed), custom.name)
        assertEquals(custom.id, stored.newsActiveSourceId)
        assertEquals("it stays in front of the defaults", custom, dao.getAll().first())
        assertTrue(stored.newsSourcesSeeded)
    }

    @Test
    fun `a seed that was interrupted does not add anything twice`() = runBlocking {
        stored = stored.copy(newsFeedUrl = CUSTOM)
        interrupted { repository().seedIfNeeded() }
        val before = dao.getAll()
        assertEquals(7, before.size)
        repository().seedIfNeeded()
        assertEquals(before, dao.getAll())
        assertEquals(before.single { it.feedUrl == CUSTOM }.id, stored.newsActiveSourceId)
        assertTrue(stored.newsSourcesSeeded)
    }

    @Test
    fun `a row the user already has keeps its name and place and stays selected`() = runBlocking {
        val mine = dao.insert(source("My BBC", " $BBC ", 3))
        stored = stored.copy(newsActiveSourceId = mine)
        repository().seedIfNeeded()
        val all = dao.getAll()
        assertEquals(6, all.size)
        assertEquals(source("My BBC", " $BBC ", 3).copy(id = mine), all.first())
        assertEquals(mine, stored.newsActiveSourceId)
    }

    @Test
    fun `deleting the selected source selects one that exists, also after an interruption`() = runBlocking {
        repository().seedIfNeeded()
        val (first, second) = dao.getAll()
        interrupted { repository().delete(first) }
        assertTrue("the row is gone and is not brought back", first.feedUrl !in urls())
        repository().delete(first)
        assertEquals(second.id, stored.newsActiveSourceId)
        assertEquals(5, dao.count())
    }

    @Test
    fun `a selection that points nowhere is repaired at the next start`() = runBlocking {
        repository().seedIfNeeded()
        stored = stored.copy(newsActiveSourceId = 999)
        repository().seedIfNeeded()
        assertEquals(dao.getAll().first().id, stored.newsActiveSourceId)
        dao.getAll().forEach { dao.delete(it) }
        repository().seedIfNeeded()
        assertNull(stored.newsActiveSourceId)
        assertEquals("an empty list is a choice", 0, dao.count())
    }

    @Test
    fun `a delete that the database refuses changes nothing`() = runBlocking {
        repository().seedIfNeeded()
        val first = dao.getAll().first()
        val refusing = object : NewsSourceDao by dao {
            override suspend fun delete(source: NewsSource) = throw IOException("disk")
        }
        assertTrue(runCatching { repository(refusing).delete(first) }.isFailure)
        assertEquals(first.id, stored.newsActiveSourceId)
        assertEquals(6, dao.count())
    }

    @Test
    fun `sources added at the same moment get different places`() = runBlocking {
        val repository = repository()
        (1..20).map { async(Dispatchers.IO) { repository.insert(source("$it", "https://e.test/$it")) } }.awaitAll()
        assertEquals((1..20).toList(), dao.getAll().map { it.sortOrder })
    }

    private companion object {
        const val DEFAULT = "https://news.google.com/rss?hl=en-US&gl=US&ceid=US:en"
        const val BBC = "https://feeds.bbci.co.uk/news/rss.xml"
        const val CUSTOM = "https://my.blog/feed"
    }
}
