package com.sysadmindoc.alarmclock.domain

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.sysadmindoc.alarmclock.data.local.AlarmDatabase
import com.sysadmindoc.alarmclock.data.local.LocalEvidenceReadResult
import com.sysadmindoc.alarmclock.data.local.LocalIncarnationEvidenceReader
import com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthorityMeta
import com.sysadmindoc.alarmclock.data.model.Alarm
import com.sysadmindoc.alarmclock.data.preferences.AppSettings
import com.sysadmindoc.alarmclock.data.preferences.PreferencesManager
import com.sysadmindoc.alarmclock.data.repository.AlarmIncidentRepository
import com.sysadmindoc.alarmclock.data.repository.AlarmRepository
import com.sysadmindoc.alarmclock.data.repository.HolidayRepository
import com.sysadmindoc.alarmclock.directboot.DirectBootAlarmCache
import com.sysadmindoc.alarmclock.service.AlarmService
import com.sysadmindoc.alarmclock.worker.AlarmHealthWorker
import com.sysadmindoc.alarmclock.worker.BootRescheduleWorker
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.DayOfWeek
import java.time.ZonedDateTime
import javax.inject.Provider
import kotlinx.coroutines.runBlocking
import org.robolectric.Shadows.shadowOf

/**
 * The real repository, scheduler, Owner, reconciler and assessor over one in-memory database, with a route that can
 * be switched. No local incarnation marker exists, as on every installation.
 */
internal class P6eRig(val context: Context, @Volatile var ownerActive: Boolean = false, onDisk: String? = null, private val projects: Boolean = false, realRoute: ProductionSchedulingRouteAuthority? = null) {
    val db = (if (onDisk == null) Room.inMemoryDatabaseBuilder(context, AlarmDatabase::class.java) else
        Room.databaseBuilder(context, AlarmDatabase::class.java, onDisk).setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING))
        .allowMainThreadQueries().build()
    val repository = AlarmRepository(db, db.alarmDao(), db.alarmGroupDao())
    var settings = AppSettings()
    /** The run attempt that the workers see. */
    var attempt = 0
    val prefs = mockk<PreferencesManager>(relaxed = true).also {
        coEvery { it.getCurrentSettings() } answers { settings }
        every { it.getCachedSettings() } answers { settings }
    }
    private val route = realRoute ?: mockk<ProductionSchedulingRouteAuthority>(relaxed = true).also {
        every { it.isOwnerRouteActive() } answers { ownerActive }
        every { it.currentRoute } answers {
            if (ownerActive) ProductionSchedulingRoute.OWNER_EXCLUSIVE else ProductionSchedulingRoute.LEGACY_ONLY
        }
    }
    private val holidays = mockk<HolidayRepository>(relaxed = true).also {
        coEvery { it.isHoliday(any()) } returns false
    }
    private val projector = if (projects) Provider {
        com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjector(
            context.createDeviceProtectedStorageContext(), db,
            com.sysadmindoc.alarmclock.directboot.DirectBootNormalProjectionCoordinator(
                com.sysadmindoc.alarmclock.directboot.DirectBootNormalSnapshotReader(context, db)
            )
        )
    } else null
    val incidents = AlarmIncidentRepository(db.alarmIncidentEventDao(), context)
    lateinit var scheduler: AlarmScheduler
    val owner: ScheduleAuthorityOwner = ScheduleAuthorityOwner(
        authorityDao = db.scheduleAuthorityDao(),
        mainSlotApplier = object : MainSlotApplier {
            override suspend fun applySlotOperation(authority: com.sysadmindoc.alarmclock.data.local.entity.ScheduleAuthority) =
                RealMainSlotApplier(scheduler).applySlotOperation(authority)
        },
        exactPermissionChecker = { context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms() },
        context = context
    )
    private val reconciler = ScheduleAuthorityReconciler(db.scheduleAuthorityDao(), owner, route, repository)
    private val noMarker = mockk<LocalIncarnationEvidenceReader>().also {
        coEvery { it.readLocalEvidence() } returns LocalEvidenceReadResult.Success(MarkerState.ABSENT, null, CompletionState.UNKNOWN)
    }
    val assessor = ScheduleAuthorityPreflightAssessor(
        repository, db.scheduleAuthorityDao(), db.durableOperationIntentDao(), noMarker, prefs, db.scheduleExceptionDao(), Provider { owner }, context, db, holidays
    )

    init {
        AlarmService.activeAlarm.set(null)
        listOf("app_prefs", "alarm_runtime_state").forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
        context.getSharedPreferences("app_prefs", 0).edit()
            .putString("schedule_zone_applied", java.time.ZoneId.systemDefault().id)
            .putString("schedule_zone_exceptions", java.time.ZoneId.systemDefault().id).commit()
        DirectBootAlarmCache.clear(context)
        loseOsReservations()
        runBlocking { db.scheduleAuthorityDao().insertMeta(ScheduleAuthorityMeta(id = 1, restoreEpoch = 9L, bootstrapState = "INITIALIZED")) }
        scheduler = AlarmScheduler(
            context = context, repository = repository, calculator = NextAlarmCalculator(), preferencesManager = prefs,
            holidayRepository = holidays, alarmIncidentRepository = incidents, weatherRepository = mockk(relaxed = true),
            scheduleAuthorityOwnerProvider = Provider { owner }, routeAuthority = route, directBootNormalProjectorProvider = projector
        )
    }

    private fun params(vararg input: Pair<String, Any?>) = mockk<WorkerParameters>(relaxed = true).also {
        every { it.runAttemptCount } answers { attempt }
        every { it.inputData } returns workDataOf(*input)
    }

    fun boot(action: String = Intent.ACTION_BOOT_COMPLETED, force: Boolean = false): Result = runBlocking {
        BootRescheduleWorker(
            context = context, workerParams = params("source_action" to action, "force_recalculate" to force), alarmScheduler = scheduler,
            holidayReconcileCoordinator = null, alarmRepository = repository, preferencesManager = prefs, upcomingCoordinator = null,
            quickAlarmScheduler = null, alarmSessionRuntimeBridge = null, sessionRuntimeBridgeAuthority = null,
            scheduleAuthorityReconciler = reconciler, routeAuthority = route, directBootNormalProjectorProvider = projector
        ).doWork()
    }

    fun health(): Result = runBlocking { AlarmHealthWorker(context, params(), repository, scheduler, reconciler, route).doWork() }

    fun watchdog(vararg input: Pair<String, Any?>): Result = runBlocking {
        com.sysadmindoc.alarmclock.worker.FireWatchdogWorker(context, params(*input), repository, prefs, incidents, route, Provider { scheduler }).doWork()
    }

    fun loseOsReservations() {
        val manager = context.getSystemService(AlarmManager::class.java)
        shadowOf(manager).scheduledAlarms.toList().forEach { manager.cancel(it.operation!!) }
    }

    /** What AlarmManager holds, by alarm id. */
    fun os(): Map<Long, List<Long>> = shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms
        .groupBy({ shadowOf(it.operation!!).savedIntent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1L) }, { it.triggerAtMs })

    fun alarm(id: Long) = runBlocking { repository.getById(id)!! }
    fun row(id: Long) = runBlocking { repository.getAuthorityByAlarmId(id) }
    fun report() = runBlocking { assessor.assessCutoverReadiness() }

    /** An alarm that rings [hours] from now, every day. */
    fun definition(hours: Long = 5, label: String = "a$hours", id: Long = 0L): Alarm {
        val at = ZonedDateTime.now().plusHours(hours).withSecond(0).withNano(0)
        return Alarm(
            id = id, hour = at.hour, minute = at.minute, label = label, isEnabled = true, generation = 1, revision = 1,
            repeatDays = DayOfWeek.values().toSet(), scheduleKind = Alarm.SCHEDULE_KIND_REPEATING,
            nextTriggerTime = at.toInstant().toEpochMilli(), createdAt = 1_000L
        )
    }

    fun create(alarm: Alarm = definition()): Long = runBlocking { repository.save(alarm).also { scheduler.schedule(repository.getById(it)!!) } }

    /** An alarm of a build before the ledger: the same alarm row and OS reservation, and no ledger row. */
    fun createBeforeLedger(alarm: Alarm = definition()): Long = create(alarm).also { id ->
        runBlocking {
            db.scheduleAuthorityDao().deleteAuthorityByAlarmId(id)
            db.issuedOccurrenceDao().deleteSlotByAlarmId(id)
        }
    }
}
