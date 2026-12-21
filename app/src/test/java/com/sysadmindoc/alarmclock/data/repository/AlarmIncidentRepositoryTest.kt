package com.sysadmindoc.alarmclock.data.repository

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import com.sysadmindoc.alarmclock.data.local.AlarmIncidentEventDao
import com.sysadmindoc.alarmclock.data.local.entity.AlarmIncidentEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AlarmIncidentRepositoryTest {

    @Test
    fun recordPrunesOldAndExcessIncidentRows() = runBlocking {
        val dao = FakeAlarmIncidentEventDao()
        val repository = AlarmIncidentRepository(dao, MinimalContext())
        val beforeRecord = System.currentTimeMillis()

        val id = repository.record(
            alarmId = 7L,
            fireId = "",
            scheduledAt = beforeRecord - 90_000L,
            eventAt = beforeRecord,
            type = AlarmIncidentEvent.TYPE_SCHEDULE,
            status = AlarmIncidentEvent.STATUS_REQUESTED,
            reasonCode = "SET_ALARM_CLOCK",
            source = "test"
        )
        val afterRecord = System.currentTimeMillis()
        val retentionMs = 30L * 24L * 60L * 60L * 1000L

        assertEquals(1L, id)
        assertEquals(1, dao.inserted.size)
        assertTrue(dao.inserted.single().fireId.startsWith("alarm-7-"))
        assertNotNull(dao.deletedBeforeMs)
        assertTrue(dao.deletedBeforeMs!! >= beforeRecord - retentionMs)
        assertTrue(dao.deletedBeforeMs!! <= afterRecord - retentionMs)
        assertEquals(100, dao.trimmedToMaxRows)
    }

    @Test
    fun recordFailureIsSwallowedAndDoesNotPrune() = runBlocking {
        val dao = FakeAlarmIncidentEventDao(failInserts = true)
        val repository = AlarmIncidentRepository(dao, MinimalContext())

        val id = repository.record(
            alarmId = 7L,
            fireId = "alarm-7-test",
            scheduledAt = 1_000L,
            eventAt = 1_500L,
            type = AlarmIncidentEvent.TYPE_AUDIO,
            status = AlarmIncidentEvent.STATUS_FAILED,
            reasonCode = "MEDIA_PLAYER_FAILED",
            source = "test"
        )

        assertNull(id)
        assertTrue(dao.inserted.isEmpty())
        assertNull(dao.deletedBeforeMs)
        assertNull(dao.trimmedToMaxRows)
    }

    @Test
    fun clearHistoryDeletesOnlyIncidentRepositoryRows() = runBlocking {
        val dao = FakeAlarmIncidentEventDao()
        val repository = AlarmIncidentRepository(dao, MinimalContext())
        dao.insert(
            AlarmIncidentEvent(
                fireId = "alarm-7-test",
                alarmId = 7L,
                scheduledAt = 1_000L,
                eventAt = 1_500L,
                elapsedMs = 500L,
                type = AlarmIncidentEvent.TYPE_AUDIO,
                status = AlarmIncidentEvent.STATUS_FAILED,
                reasonCode = "MEDIA_PLAYER_FAILED",
                source = "test",
                sdkInt = 35,
                standbyBucket = "ACTIVE_10",
                exactAlarmAllowed = "TRUE",
                notificationPermissionGranted = "TRUE",
                fullScreenIntentAllowed = "TRUE",
                batteryOptimizationsIgnored = "TRUE",
                algorithmVersion = AlarmIncidentEvent.VALUE_NONE
            )
        )

        repository.clearHistory()

        assertTrue(dao.inserted.isEmpty())
        assertTrue(dao.deleteAllCalled)
        assertFalse(dao.deleteOlderThanCalled)
    }

    @Test
    fun occurrenceDeliveryCountRequiresExactProducerTupleForProvenDelivery() = runBlocking {
        val dao = FakeAlarmIncidentEventDao()
        val repository = AlarmIncidentRepository(dao, MinimalContext())
        val alarmId = 42L
        val scheduledAt = 1000L

        fun makeIncident(type: String, status: String, reasonCode: String = "TEST"): AlarmIncidentEvent {
            return AlarmIncidentEvent(
                fireId = "alarm-42-1000",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                eventAt = 1005L,
                elapsedMs = 500L,
                type = type,
                status = status,
                reasonCode = reasonCode,
                source = "test",
                sdkInt = 35,
                standbyBucket = "ACTIVE_10",
                exactAlarmAllowed = "TRUE",
                notificationPermissionGranted = "TRUE",
                fullScreenIntentAllowed = "TRUE",
                batteryOptimizationsIgnored = "TRUE",
                algorithmVersion = AlarmIncidentEvent.VALUE_NONE
            )
        }

        // Record a REQUESTED FGS incident (merely requested, not accepted)
        dao.insert(makeIncident(AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE, AlarmIncidentEvent.STATUS_REQUESTED))
        // Record a FAILED FGS incident (service start failed)
        dao.insert(makeIncident(AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE, AlarmIncidentEvent.STATUS_FAILED))
        // Record an UNKNOWN status incident
        dao.insert(makeIncident(AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE, AlarmIncidentEvent.STATUS_UNKNOWN))
        // Record a RECEIVED FGS incident before startAlarm (START_COMMAND_RECEIVED recorded before startForeground or audio)
        dao.insert(makeIncident(AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE, AlarmIncidentEvent.STATUS_RECEIVED, reasonCode = "START_COMMAND_RECEIVED"))
        // Record a BROADCAST arrival incident
        dao.insert(makeIncident(AlarmIncidentEvent.TYPE_BROADCAST, AlarmIncidentEvent.STATUS_RECEIVED))

        // Record SUCCEEDED events that are NOT proven user-facing delivery
        dao.insert(makeIncident(AlarmIncidentEvent.TYPE_FOREGROUND_PROMOTION, AlarmIncidentEvent.STATUS_SUCCEEDED, reasonCode = "PLACEHOLDER_FOREGROUND_STARTED"))
        dao.insert(makeIncident(AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE, AlarmIncidentEvent.STATUS_SUCCEEDED, reasonCode = "DUPLICATE_START_COMMAND_IGNORED"))
        dao.insert(makeIncident(AlarmIncidentEvent.TYPE_AUDIO, AlarmIncidentEvent.STATUS_SUCCEEDED, reasonCode = "BACKUP_SOUND_ESCALATED"))

        // None of these prove user-facing alarm delivery
        assertEquals(0, repository.occurrenceDeliveryCount(alarmId, scheduledAt))

        // Record an ALARM_NOTIFICATION_POSTED incident (real firing notification posted!)
        dao.insert(makeIncident(AlarmIncidentEvent.TYPE_NOTIFICATION, AlarmIncidentEvent.STATUS_SUCCEEDED, reasonCode = "ALARM_NOTIFICATION_POSTED"))

        // ALARM_NOTIFICATION_POSTED counts as positive delivery proof!
        assertEquals(1, repository.occurrenceDeliveryCount(alarmId, scheduledAt))
    }

    @Test
    fun realRoomSqliteExecutionTestForPositiveDeliveryProof() = runBlocking {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val roomDb = androidx.room.Room.inMemoryDatabaseBuilder(
            context,
            com.sysadmindoc.alarmclock.data.local.AlarmDatabase::class.java
        ).allowMainThreadQueries().build()

        val realDao = roomDb.alarmIncidentEventDao()
        val repository = AlarmIncidentRepository(realDao, MinimalContext())
        val alarmId = 42L
        val scheduledAt = 1000L

        fun makeIncident(type: String, status: String, reasonCode: String): AlarmIncidentEvent {
            return AlarmIncidentEvent(
                fireId = "alarm-42-1000",
                alarmId = alarmId,
                scheduledAt = scheduledAt,
                eventAt = 1005L,
                elapsedMs = 500L,
                type = type,
                status = status,
                reasonCode = reasonCode,
                source = "test",
                sdkInt = 35,
                standbyBucket = "ACTIVE_10",
                exactAlarmAllowed = "TRUE",
                notificationPermissionGranted = "TRUE",
                fullScreenIntentAllowed = "TRUE",
                batteryOptimizationsIgnored = "TRUE",
                algorithmVersion = AlarmIncidentEvent.VALUE_NONE
            )
        }

        // 1. Non-delivery / unproven incidents inserted into real Room SQLite DB
        realDao.insert(makeIncident(AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE, AlarmIncidentEvent.STATUS_REQUESTED, "START_FOREGROUND_SERVICE"))
        realDao.insert(makeIncident(AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE, AlarmIncidentEvent.STATUS_RECEIVED, "START_COMMAND_RECEIVED"))
        realDao.insert(makeIncident(AlarmIncidentEvent.TYPE_FOREGROUND_PROMOTION, AlarmIncidentEvent.STATUS_SUCCEEDED, "PLACEHOLDER_FOREGROUND_STARTED"))
        realDao.insert(makeIncident(AlarmIncidentEvent.TYPE_AUDIO, AlarmIncidentEvent.STATUS_SUCCEEDED, "BACKUP_SOUND_ESCALATED"))

        // Real Room SQL query evaluates to 0
        assertEquals(0, repository.occurrenceDeliveryCount(alarmId, scheduledAt))

        // 2. Proven user-facing delivery incidents inserted into real Room SQLite DB
        realDao.insert(makeIncident(AlarmIncidentEvent.TYPE_NOTIFICATION, AlarmIncidentEvent.STATUS_SUCCEEDED, "ALARM_NOTIFICATION_POSTED"))

        // Real Room SQL query evaluates to 1
        assertEquals(1, repository.occurrenceDeliveryCount(alarmId, scheduledAt))

        roomDb.close()
    }

    private class MinimalContext : ContextWrapper(null) {
        override fun getPackageName(): String = "com.sysadmindoc.alarmclock"

        override fun getSystemService(name: String): Any? = null

        override fun checkPermission(permission: String, pid: Int, uid: Int): Int {
            return PackageManager.PERMISSION_GRANTED
        }
    }

    private class FakeAlarmIncidentEventDao(
        private val failInserts: Boolean = false
    ) : AlarmIncidentEventDao {
        val inserted = mutableListOf<AlarmIncidentEvent>()
        var deletedBeforeMs: Long? = null
        var trimmedToMaxRows: Int? = null
        var deleteAllCalled: Boolean = false
        var deleteOlderThanCalled: Boolean = false
        private var nextId = 1L

        override suspend fun insert(event: AlarmIncidentEvent): Long {
            if (failInserts) error("insert failed")
            val id = nextId++
            inserted += event.copy(id = id)
            return id
        }

        override fun observeRecent(limit: Int): Flow<List<AlarmIncidentEvent>> {
            return flowOf(recent(limit))
        }

        override suspend fun getRecent(limit: Int): List<AlarmIncidentEvent> {
            return recent(limit)
        }

        override suspend fun countByOccurrenceAndType(
            alarmId: Long,
            scheduledAt: Long,
            type: String
        ): Int = inserted.count {
            it.alarmId == alarmId && it.scheduledAt == scheduledAt && it.type == type
        }

        override suspend fun countPositiveAcceptedDeliveryByOccurrence(
            alarmId: Long,
            scheduledAt: Long
        ): Int = inserted.count {
            it.alarmId == alarmId &&
                it.scheduledAt == scheduledAt &&
                it.status == AlarmIncidentEvent.STATUS_SUCCEEDED &&
                (
                    (it.type == AlarmIncidentEvent.TYPE_NOTIFICATION && it.reasonCode == "ALARM_NOTIFICATION_POSTED") ||
                    (it.type == AlarmIncidentEvent.TYPE_AUDIO && it.reasonCode in listOf(
                        "MEDIA3_PLAYER_STARTED",
                        "MEDIA_PLAYER_STARTED",
                        "DEFAULT_FALLBACK_STARTED",
                        "MEDIA3_INTERNET_RADIO_STARTED",
                        "SPOTIFY_PLAYBACK_CONFIRMED"
                    ))
                )
        }

        override suspend fun countDismissedIncidentsByOccurrence(
            alarmId: Long,
            scheduledAt: Long
        ): Int = inserted.count {
            it.alarmId == alarmId &&
                it.scheduledAt == scheduledAt &&
                it.type == AlarmIncidentEvent.TYPE_USER_ACTION &&
                it.status == AlarmIncidentEvent.STATUS_SUCCEEDED &&
                it.reasonCode in listOf("DISMISSED", "MAX_SNOOZE_DISMISSED")
        }

        override suspend fun findRecentDismissedScheduledTimes(
            alarmId: Long
        ): List<Long> = inserted
            .filter {
                it.alarmId == alarmId &&
                    it.status == AlarmIncidentEvent.STATUS_SUCCEEDED &&
                    it.reasonCode in listOf("DISMISSED", "MAX_SNOOZE_DISMISSED") &&
                    it.scheduledAt > 0L
            }
            .sortedByDescending { it.eventAt }
            .map { it.scheduledAt }
            .distinct()
            .take(5)

        override suspend fun findSucceededIncidentsByOccurrence(
            alarmId: Long,
            scheduledAt: Long
        ): List<AlarmIncidentEvent> = inserted
            .filter {
                it.alarmId == alarmId &&
                    it.scheduledAt == scheduledAt &&
                    it.status == AlarmIncidentEvent.STATUS_SUCCEEDED
            }
            .sortedWith(compareByDescending<AlarmIncidentEvent> { it.eventAt }.thenByDescending { it.id })

        override suspend fun deleteOlderThan(beforeMs: Long) {
            deleteOlderThanCalled = true
            deletedBeforeMs = beforeMs
            inserted.removeAll { it.eventAt < beforeMs }
        }

        override suspend fun trimToLatest(maxRows: Int) {
            trimmedToMaxRows = maxRows
            val keepIds = recent(maxRows).map { it.id }.toSet()
            inserted.removeAll { it.id !in keepIds }
        }

        override suspend fun deleteAll() {
            deleteAllCalled = true
            inserted.clear()
        }

        override suspend fun countQuickOutputOrScheduleEvidence(
            alarmId: Long,
            scheduledAt: Long
        ): Int = inserted.count {
            it.alarmId == alarmId &&
                it.scheduledAt == scheduledAt &&
                (
                    (it.type == AlarmIncidentEvent.TYPE_SCHEDULE &&
                        it.status == AlarmIncidentEvent.STATUS_SUCCEEDED &&
                        it.reasonCode.startsWith("QUICK_BOUNDED_LATE_REFIRE_")) ||
                        (it.type == AlarmIncidentEvent.TYPE_BROADCAST && it.status == AlarmIncidentEvent.STATUS_RECEIVED) ||
                        (it.type == AlarmIncidentEvent.TYPE_FOREGROUND_SERVICE &&
                            it.status in listOf(AlarmIncidentEvent.STATUS_REQUESTED, AlarmIncidentEvent.STATUS_SUCCEEDED)) ||
                        (it.type == AlarmIncidentEvent.TYPE_NOTIFICATION &&
                            it.status == AlarmIncidentEvent.STATUS_SUCCEEDED &&
                            it.reasonCode == "ALARM_NOTIFICATION_POSTED") ||
                        (it.type == AlarmIncidentEvent.TYPE_AUDIO && it.status == AlarmIncidentEvent.STATUS_SUCCEEDED)
                    )
        }

        private fun recent(limit: Int): List<AlarmIncidentEvent> {
            return inserted.sortedWith(
                compareByDescending<AlarmIncidentEvent> { it.eventAt }
                    .thenByDescending { it.id }
            ).take(limit)
        }
    }
}
