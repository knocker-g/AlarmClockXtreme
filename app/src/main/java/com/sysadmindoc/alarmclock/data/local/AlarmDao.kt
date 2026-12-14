package com.sysadmindoc.alarmclock.data.local

import androidx.room.*
import com.sysadmindoc.alarmclock.data.model.Alarm
import kotlinx.coroutines.flow.Flow

@Dao
interface AlarmDao {

    @Query("SELECT * FROM alarms ORDER BY sortOrder ASC, hour ASC, minute ASC, id ASC")
    fun observeAll(): Flow<List<Alarm>>

    @Query("SELECT * FROM alarms WHERE isEnabled = 1 ORDER BY nextTriggerTime ASC")
    fun observeEnabled(): Flow<List<Alarm>>

    @Query("SELECT * FROM alarms WHERE id = :id")
    suspend fun getById(id: Long): Alarm?

    @Query("SELECT * FROM alarms WHERE isEnabled = 1")
    suspend fun getEnabled(): List<Alarm>

    @Query("SELECT * FROM alarms WHERE isEnabled = 1 AND (kind = 'NORMAL' OR kind = '' OR kind IS NULL)")
    suspend fun getEnabledNormalAlarms(): List<Alarm>

    @Query("SELECT * FROM alarms ORDER BY sortOrder ASC, hour ASC, minute ASC, id ASC")
    suspend fun getAll(): List<Alarm>

    @Query("SELECT * FROM alarms WHERE kind = 'NORMAL' OR kind = '' OR kind IS NULL ORDER BY sortOrder ASC, hour ASC, minute ASC, id ASC")
    suspend fun getAllNormalAlarms(): List<Alarm>

    @Query("SELECT * FROM alarms WHERE kind = 'QUICK'")
    suspend fun getPendingQuickAlarms(): List<Alarm>

    // Only consider alarms with a real future trigger so the "next alarm" surface
    // (notification, widget, dashboard) doesn't latch onto a stale trigger from a
    // disabled-then-re-enabled alarm whose nextTriggerTime hasn't been recomputed yet.
    @Query("SELECT * FROM alarms WHERE isEnabled = 1 AND nextTriggerTime > 0 ORDER BY nextTriggerTime ASC LIMIT 1")
    suspend fun getNextAlarm(): Alarm?

    @Query("SELECT * FROM alarms WHERE isEnabled = 1 AND nextTriggerTime > 0 ORDER BY nextTriggerTime ASC LIMIT 1")
    fun observeNextAlarm(): Flow<Alarm?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(alarm: Alarm): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(alarms: List<Alarm>): List<Long>

    @Update
    suspend fun update(alarm: Alarm)

    @Delete
    suspend fun delete(alarm: Alarm)

    @Query("DELETE FROM alarms")
    suspend fun deleteAll()

    @Query("DELETE FROM alarms WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("UPDATE alarms SET isEnabled = :enabled, nextTriggerTime = :nextTrigger WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean, nextTrigger: Long)

    @Query("UPDATE alarms SET isEnabled = 0, nextTriggerTime = 0 WHERE id = :id AND kind = 'QUICK' AND quickTriggerEpochMs = :expectedTriggerEpochMs")
    suspend fun disableQuickIfIdentityMatches(id: Long, expectedTriggerEpochMs: Long): Int

    @Query("DELETE FROM alarms WHERE id = :id AND kind = 'QUICK' AND quickTriggerEpochMs = :expectedTriggerEpochMs")
    suspend fun deleteQuickIfIdentityMatches(id: Long, expectedTriggerEpochMs: Long): Int

    @Query("UPDATE alarms SET nextTriggerTime = :nextTrigger WHERE id = :id")
    suspend fun updateNextTrigger(id: Long, nextTrigger: Long)

    @Query("UPDATE alarms SET nextTriggerTime = :newTrigger WHERE id = :id AND nextTriggerTime = :expectedTrigger")
    suspend fun casUpdateNextTrigger(id: Long, expectedTrigger: Long, newTrigger: Long): Int

    @Query("UPDATE alarms SET isEnabled = 0, nextTriggerTime = 0 WHERE id = :id AND nextTriggerTime = :expectedTrigger AND isEnabled = 1")
    suspend fun casDisableOneShot(id: Long, expectedTrigger: Long): Int

    @Query("""
        UPDATE alarms
        SET nextTriggerTime = :newTrigger
        WHERE id = :id
          AND nextTriggerTime = :expectedTrigger
          AND EXISTS (
              SELECT 1 FROM schedule_authority
              WHERE alarmId = :id
                AND scheduleRevision = :expectedRevision
                AND instanceToken = :instanceToken
                AND restoreEpoch = :restoreEpoch
                AND definitionRevision = :definitionRevision
          )
    """)
    suspend fun casUpdateNextTriggerWithStrictAuthority(
        id: Long,
        expectedTrigger: Long,
        newTrigger: Long,
        expectedRevision: Long,
        instanceToken: String,
        restoreEpoch: Long,
        definitionRevision: Long
    ): Int

    @Query("""
        UPDATE alarms
        SET nextTriggerTime = :newTrigger
        WHERE id = :id
          AND EXISTS (
              SELECT 1 FROM schedule_authority
              WHERE alarmId = :id
                AND scheduleRevision = :expectedRevision
                AND instanceToken = :instanceToken
                AND restoreEpoch = :restoreEpoch
                AND definitionRevision = :definitionRevision
          )
    """)
    suspend fun casUpdateNextTriggerInitialWithAuthority(
        id: Long,
        newTrigger: Long,
        expectedRevision: Long,
        instanceToken: String,
        restoreEpoch: Long,
        definitionRevision: Long
    ): Int

    @Query("""
        UPDATE alarms
        SET isEnabled = :enabled, nextTriggerTime = :nextTrigger
        WHERE id = :id
          AND EXISTS (
              SELECT 1 FROM schedule_authority
              WHERE alarmId = :id
                AND scheduleRevision = :expectedRevision
                AND instanceToken = :instanceToken
                AND restoreEpoch = :restoreEpoch
                AND definitionRevision = :definitionRevision
          )
    """)
    suspend fun casSetEnabledWithStrictAuthority(
        id: Long,
        enabled: Boolean,
        nextTrigger: Long,
        expectedRevision: Long,
        instanceToken: String,
        restoreEpoch: Long,
        definitionRevision: Long
    ): Int

    @Query("SELECT COUNT(*) FROM alarms WHERE `group` = :groupName AND id != :excludedId")
    suspend fun countAlarmsByGroup(groupName: String, excludedId: Long): Int

    @Query("SELECT * FROM alarms WHERE `group` = :groupName")
    suspend fun getAlarmsByGroup(groupName: String): List<Alarm>

    @Query("UPDATE alarms SET `group` = '' WHERE `group` = :groupName")
    suspend fun clearGroupFromAlarms(groupName: String)

    @Transaction
    suspend fun updateAlarmsEnabled(alarms: List<Alarm>) {
        alarms.forEach { alarm ->
            setEnabled(alarm.id, alarm.isEnabled, alarm.nextTriggerTime)
        }
    }

    @Query("SELECT COALESCE(MAX(sortOrder), 0) FROM alarms")
    suspend fun maxSortOrder(): Int

    @Query("UPDATE alarms SET sortOrder = :sortOrder WHERE id = :id")
    suspend fun updateSortOrder(id: Long, sortOrder: Int)

    @Transaction
    suspend fun updateSortOrders(idsInOrder: List<Long>) {
        idsInOrder.forEachIndexed { index, id ->
            updateSortOrder(id, (index + 1) * SORT_ORDER_STEP)
        }
    }

    @Transaction
    suspend fun insertAllWithStableOrder(alarms: List<Alarm>): List<Long> {
        val start = maxSortOrder()
        return insertAll(
            alarms.mapIndexed { index, alarm ->
                alarm.copy(sortOrder = start + (index + 1) * SORT_ORDER_STEP)
            }
        )
    }

    companion object {
        const val SORT_ORDER_STEP = 1_000
    }
}
