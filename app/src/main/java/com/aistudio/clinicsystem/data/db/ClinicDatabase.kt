package com.aistudio.clinicsystem.data.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface UserDao {
    @Query("SELECT * FROM users WHERE phone = :phone LIMIT 1")
    suspend fun getUserByPhone(phone: String): UserEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertUser(user: UserEntity): Long

    @Update
    suspend fun updateUser(user: UserEntity)

    @Query("SELECT * FROM users ORDER BY registeredTimestamp DESC")
    fun getAllUsersFlow(): Flow<List<UserEntity>>

    @Query("SELECT * FROM users WHERE role = 'STAFF'")
    suspend fun getStaffUsers(): List<UserEntity>
}

@Dao
interface AppointmentDao {
    @Query("SELECT * FROM appointments WHERE patientPhone = :phone ORDER BY date ASC, time ASC")
    fun getAppointmentsByPatientFlow(phone: String): Flow<List<AppointmentEntity>>

    @Query("SELECT * FROM appointments ORDER BY date ASC, time ASC")
    fun getAllAppointmentsFlow(): Flow<List<AppointmentEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAppointment(appointment: AppointmentEntity): Long

    @Update
    suspend fun updateAppointment(appointment: AppointmentEntity)

    @Query("SELECT * FROM appointments WHERE id = :id LIMIT 1")
    suspend fun getAppointmentById(id: String): AppointmentEntity?

    // M3B.4: lookup by server-assigned ID (used by WebSocket events)
    @Query("SELECT * FROM appointments WHERE serverId = :serverId LIMIT 1")
    suspend fun getAppointmentByServerId(serverId: Int): AppointmentEntity?

    @Query("DELETE FROM appointments WHERE id = :id")
    suspend fun deleteAppointmentById(id: String)

    @Query("DELETE FROM appointments WHERE patientPhone = :phone")
    suspend fun deleteAppointmentsByPatient(phone: String)

    @Query("SELECT * FROM appointments WHERE clientRequestId = :requestId LIMIT 1")
    suspend fun getAppointmentByClientRequestId(requestId: String): AppointmentEntity?
}

@Dao
interface QueueSnapshotDao {
    @Query("SELECT * FROM queue_snapshots ORDER BY position ASC")
    fun getAllQueueSnapshotsFlow(): Flow<List<QueueSnapshotEntity>>

    @Query("SELECT * FROM queue_snapshots ORDER BY position ASC")
    suspend fun getAllQueueSnapshots(): List<QueueSnapshotEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertQueueSnapshots(snapshots: List<QueueSnapshotEntity>)

    /** TASK-7: per-queue cache replacement — drop one specialist's rows. */
    @Query("DELETE FROM queue_snapshots WHERE specialistId = :specialistId")
    suspend fun deleteBySpecialist(specialistId: Int)

    @Query("DELETE FROM queue_snapshots")
    suspend fun clearQueueSnapshots()
}

@Dao
interface PendingSyncDao {
    @Query("SELECT * FROM pending_syncs ORDER BY timestamp ASC")
    suspend fun getAllPendingSyncs(): List<PendingSyncEntity>

    @Query("SELECT * FROM pending_syncs ORDER BY timestamp ASC")
    fun observeAllPendingSyncs(): kotlinx.coroutines.flow.Flow<List<PendingSyncEntity>>

    // M3B.3: Outbox queries
    @Query("SELECT * FROM pending_syncs WHERE status = 'PENDING' AND (nextRetryAt IS NULL OR nextRetryAt <= :now) ORDER BY timestamp ASC")
    suspend fun getPendingForRetry(now: Long = System.currentTimeMillis()): List<PendingSyncEntity>

    /**
     * Stage 3.9 (H-4 fix): returns PROCESSING rows whose `updatedAt` is
     * older than [staleBefore]. This avoids reclaiming a row that is
     * currently being processed by another SyncWorker invocation.
     *
     * 5-minute threshold: long enough for any legitimate network call to
     * complete; short enough that a crashed worker's row is recovered
     * on the next sync cycle.
     */
    @Query("SELECT * FROM pending_syncs WHERE status = 'PROCESSING' AND updatedAt < :staleBefore ORDER BY timestamp ASC")
    suspend fun getStuckProcessing(staleBefore: Long): List<PendingSyncEntity>

    @Query("SELECT * FROM pending_syncs WHERE status = 'DEAD_LETTER' ORDER BY timestamp ASC")
    suspend fun getDeadLettered(): List<PendingSyncEntity>

    @Query("UPDATE pending_syncs SET status = :status, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateStatus(
        id: String,
        status: String,
        updatedAt: Long = System.currentTimeMillis(),
    )

    /** TASK-2: rewrite the stored payload of an outbox row (draft amendment). */
    @Query("UPDATE pending_syncs SET payload = :payload, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updatePayload(
        id: String,
        payload: String,
        updatedAt: Long = System.currentTimeMillis(),
    )

    /** TASK-2: drop outbox rows of the given types for a client request id. */
    @Query("DELETE FROM pending_syncs WHERE clientRequestId = :requestId AND type IN (:types)")
    suspend fun deleteByClientRequestIdAndTypes(
        requestId: String,
        types: List<String>,
    )

    @Query(
        """UPDATE pending_syncs
           SET status = :status, retryCount = :retryCount,
               lastError = :error, nextRetryAt = :nextRetryAt,
               updatedAt = :updatedAt
           WHERE id = :id""",
    )
    suspend fun updateRetryState(
        id: String,
        status: String,
        retryCount: Int,
        error: String?,
        nextRetryAt: Long?,
        updatedAt: Long = System.currentTimeMillis(),
    )

    /**
     * Stage 3.6 (NET-7 fix): updates retry state with the HTTP status code
     * of the last failure. Used by [ClinicRepository.retryUnsyncedWrites]
     * to distinguish 4xx (DEAD_LETTER) from 5xx (retry).
     */
    @Query(
        """UPDATE pending_syncs
           SET status = :status, retryCount = :retryCount,
               lastError = :error, nextRetryAt = :nextRetryAt,
               lastHttpCode = :httpCode,
               updatedAt = :updatedAt
           WHERE id = :id""",
    )
    suspend fun updateRetryStateWithHttpCode(
        id: String,
        status: String,
        retryCount: Int,
        error: String?,
        nextRetryAt: Long?,
        httpCode: Int?,
        updatedAt: Long = System.currentTimeMillis(),
    )

    @Query("DELETE FROM pending_syncs WHERE status = 'COMPLETED'")
    suspend fun deleteCompleted()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPendingSync(sync: PendingSyncEntity)

    @Delete
    suspend fun deletePendingSync(sync: PendingSyncEntity)

    @Query("DELETE FROM pending_syncs")
    suspend fun clearPendingSyncs()

    /**
     * Stage 3.2 (H-1 fix): atomically claims PENDING + stale-PROCESSING
     * rows for processing. The SELECT + UPDATE happens in a single Room
     * transaction, so concurrent SyncWorker invocations CANNOT claim the
     * same row.
     *
     * Returns the list of claimed rows (with status already flipped to
     * PROCESSING). The caller processes each row, then either marks it
     * COMPLETED + deletes, or calls [updateRetryStateWithHttpCode] on
     * failure.
     *
     * The [staleBefore] parameter is the cutoff for stale-PROCESSING
     * recovery (typically `now - 5min`).
     */
    @Transaction
    suspend fun claimForProcessing(staleBefore: Long): List<PendingSyncEntity> {
        val pending = getPendingForRetry()
        val stuck = getStuckProcessing(staleBefore)
        val allToProcess = pending + stuck
        // Mark each row as PROCESSING — sets `updatedAt` to now, which
        // prevents another worker from reclaiming it within the 5-min
        // stale threshold.
        //
        // FIX (ClinicRepositorySyncTest): return the UPDATED entities — the
        // previous version updated the rows in the DB but returned the
        // stale PENDING copies, so any caller reading `status` off the
        // result saw a lie. The copy mirrors updateStatus (status +
        // updatedAt = now).
        val now = System.currentTimeMillis()
        val claimed = ArrayList<PendingSyncEntity>(allToProcess.size)
        for (sync in allToProcess) {
            updateStatus(sync.id, "PROCESSING")
            claimed.add(sync.copy(status = "PROCESSING", updatedAt = now))
        }
        return claimed
    }
}

@Dao
interface MedicalRecordDao {
    @Query("SELECT * FROM medical_records WHERE patientPhone = :phone ORDER BY timestamp DESC")
    fun getRecordsByPatientFlow(phone: String): Flow<List<MedicalRecordEntity>>

    @Query("SELECT * FROM medical_records ORDER BY timestamp DESC")
    fun getAllRecordsFlow(): Flow<List<MedicalRecordEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRecord(record: MedicalRecordEntity): Long

    /** TASK-3: update after an EMR v2 save anchors the note server-side. */
    @Update
    suspend fun updateRecord(record: MedicalRecordEntity)

    @Query("SELECT * FROM medical_records WHERE id = :id LIMIT 1")
    suspend fun getRecordById(id: String): MedicalRecordEntity?

    // Stage 3.5 (H-9 fix): lookup by server-assigned ID — used by NBR
    // saveFetchResult to dedup server-fetched records.
    @Query("SELECT * FROM medical_records WHERE serverId = :serverId LIMIT 1")
    suspend fun getMedicalRecordByServerId(serverId: Int): MedicalRecordEntity?

    @Query("DELETE FROM medical_records WHERE patientPhone = :phone")
    suspend fun deleteRecordsByPatient(phone: String)
}

@Dao
interface SyncLogDao {
    @Query("SELECT * FROM sync_logs ORDER BY timestamp DESC LIMIT 30")
    fun getRecentLogsFlow(): Flow<List<SyncLogEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLog(log: SyncLogEntity)

    @Query("DELETE FROM sync_logs")
    suspend fun clearLogs()

    // P0-2 audit fix: added for unit-test verification of WS event handlers.
    // Returns all logs (no limit) — used only in tests to assert that the
    // WS handler wrote the expected sync log entries.
    @Query("SELECT * FROM sync_logs ORDER BY timestamp DESC")
    suspend fun getAllSyncLogs(): List<SyncLogEntity>
}

/**
 * P-04: DoctorDao — DAO для справочника врачей.
 */
@Dao
interface DoctorDao {
    @Query("SELECT * FROM doctors WHERE isActive = 1 ORDER BY fullName")
    fun getAllDoctors(): Flow<List<DoctorEntity>>

    @Query("SELECT * FROM doctors WHERE id = :id")
    suspend fun getDoctorById(id: String): DoctorEntity?

    @Query("SELECT * FROM doctors WHERE serverId = :serverId")
    suspend fun getDoctorByServerId(serverId: Int): DoctorEntity?

    @Query("SELECT * FROM doctors WHERE fullName = :fullName LIMIT 1")
    suspend fun getDoctorByFullName(fullName: String): DoctorEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDoctors(doctors: List<DoctorEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDoctor(doctor: DoctorEntity)

    @Query("DELETE FROM doctors")
    suspend fun clearDoctors()

    @Query("SELECT MAX(updatedAt) FROM doctors")
    suspend fun getLastUpdated(): Long?

    @Query("SELECT COUNT(*) FROM doctors")
    suspend fun getDoctorCount(): Int

    @Query("SELECT * FROM doctors WHERE isActive = 1 ORDER BY fullName")
    suspend fun getAllDoctorsOnce(): List<DoctorEntity>
}

/**
 * LabResultDao — DAO for lab_results table.
 * Stores lab results from GET /api/v1/mobile/lab/results.
 */
@Dao
interface LabResultDao {
    @Query("SELECT * FROM lab_results WHERE patientPhone = :patientPhone ORDER BY performedAt DESC")
    fun getResultsByPatientFlow(patientPhone: String): Flow<List<LabResultEntity>>

    @Query("SELECT * FROM lab_results ORDER BY performedAt DESC")
    fun getAllResultsFlow(): Flow<List<LabResultEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(results: List<LabResultEntity>)

    @Query("SELECT * FROM lab_results WHERE serverId = :serverId LIMIT 1")
    suspend fun getLabResultByServerId(serverId: Int): LabResultEntity?

    @Query("DELETE FROM lab_results WHERE patientPhone = :patientPhone")
    suspend fun clearResultsByPatient(patientPhone: String)

    @Query("DELETE FROM lab_results")
    suspend fun clearAll()

    @Query("SELECT * FROM lab_results WHERE patientPhone = :patientPhone ORDER BY performedAt DESC")
    suspend fun getResultsByPatientOnce(patientPhone: String): List<LabResultEntity>
}

@Database(
    entities = [
        UserEntity::class,
        AppointmentEntity::class,
        MedicalRecordEntity::class,
        SyncLogEntity::class,
        QueueSnapshotEntity::class,
        PendingSyncEntity::class,
        DoctorEntity::class,
        LabResultEntity::class,
    ],
    // TASK-7: bumped 10 → 11 (queue identity columns queueId/specialistId/day).
    version = 11,
    // Export JSON schemas to app/schemas/com.aistudio.clinicsystem.data.db.ClinicDatabase/<version>.json
    // on KSP build; commit each version for MigrationTestHelper.
    exportSchema = true,
)
abstract class ClinicDatabase : RoomDatabase() {
    abstract fun userDao(): UserDao

    abstract fun appointmentDao(): AppointmentDao

    abstract fun medicalRecordDao(): MedicalRecordDao

    abstract fun syncLogDao(): SyncLogDao

    abstract fun queueSnapshotDao(): QueueSnapshotDao

    abstract fun pendingSyncDao(): PendingSyncDao

    abstract fun doctorDao(): DoctorDao // P-04: doctor directory DAO

    abstract fun labResultDao(): LabResultDao // Stage 6: lab results DAO
}
