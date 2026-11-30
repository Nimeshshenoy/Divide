package com.example.divide.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object for all financial and sync operations.
 */
@Dao
interface ExpenseDao {

    // --- READ OPERATIONS ---

    @Transaction
    @Query("SELECT * FROM groups ORDER BY createdAt DESC")
    fun getAllTripsWithDetails(): Flow<List<TripWithDetails>>

    @Transaction
    @Query("SELECT * FROM `groups` WHERE id = :groupId")
    suspend fun getTripWithDetailsById(groupId: String): TripWithDetails?

    @Query("SELECT id FROM `groups`")
    suspend fun getAllTripIds(): List<String>

    @Query("SELECT * FROM profile WHERE id = 0")
    fun getProfile(): Flow<Profile?>

    // --- BASE WRITE OPERATIONS ---

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertGroup(group: Group)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertUser(user: User)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertExpense(expense: Expense)

    // Task 3: IGNORE duplicate events to maintain an immutable log
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSyncEvent(event: SyncEvent)

    @Update
    suspend fun updateGroup(group: Group)

    @Update
    suspend fun updateExpense(expense: Expense)

    @Delete
    suspend fun deleteGroup(group: Group)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertProfile(profile: Profile)

    // --- LOOKUP OPERATIONS (For Sync/Conflict Resolution) ---

    @Query("SELECT * FROM sync_events WHERE eventId = :eventId")
    suspend fun getSyncEventById(eventId: String): SyncEvent?

    @Query("SELECT * FROM expenses WHERE id = :expenseId")
    suspend fun getExpenseById(expenseId: String): Expense?

    @Query("SELECT * FROM `groups` WHERE id = :groupId")
    suspend fun getGroupById(groupId: String): Group?

    @Query("SELECT * FROM users WHERE id = :userId")
    suspend fun getUserById(userId: String): User?

    @Query("""
        SELECT EXISTS(
            SELECT 1
            FROM users
            WHERE id = :userId
            AND groupId = :groupId
        )
    """)
    suspend fun isUserMemberOfGroup(
        userId: String,
        groupId: String
    ): Boolean

    @Query("SELECT eventId FROM sync_events WHERE groupId = :groupId")
    suspend fun getSyncEventIdsForGroup(groupId: String): List<String>

    @Query("SELECT * FROM sync_events WHERE groupId = :groupId ORDER BY createdAt ASC")
    fun getSyncEventsFlowForGroup(groupId: String): Flow<List<SyncEvent>>

    @Query("""
        SELECT e.* FROM sync_events e
        INNER JOIN local_event_origins o ON e.eventId = o.eventId
        WHERE e.groupId = :groupId
        ORDER BY e.createdAt ASC
    """)
    fun getLocalSyncEventsFlowForGroup(groupId: String): Flow<List<SyncEvent>>

    @Query("SELECT * FROM sync_events WHERE groupId = :groupId AND type = 'ADD_TRIP' LIMIT 1")
    suspend fun getAddTripSyncEventForGroup(groupId: String): SyncEvent?

    @Query("SELECT * FROM sync_events WHERE groupId = :groupId AND eventId IN (:eventIds)")
    suspend fun getSyncEventsByIds(groupId: String, eventIds: List<String>): List<SyncEvent>

    @Query("SELECT * FROM users WHERE groupId = :groupId AND isLocalPlayer = 1 LIMIT 1")
    suspend fun getLocalUserForGroup(groupId: String): User?

    @Delete
    suspend fun deleteUser(user: User)

    @Query("DELETE FROM users WHERE id LIKE 'simulated_%' OR name LIKE '%Test Device%'")
    suspend fun deleteSimulatedUsers()

    @Query("SELECT * FROM users WHERE isLocalPlayer = 1 AND id != :profileUserId")
    suspend fun getLegacyLocalUsers(profileUserId: String): List<User>

    @Query("SELECT * FROM users WHERE id = :userId AND groupId = :groupId LIMIT 1")
    suspend fun getUserByIdAndGroup(userId: String, groupId: String): User?

    @Query("UPDATE users SET id = :newUserId WHERE id = :oldUserId AND groupId = :groupId")
    suspend fun updateUserIdForLocalPlayer(oldUserId: String, groupId: String, newUserId: String)

    @Transaction
    suspend fun reconcileLegacyLocalUserIds(profileUserId: String) {
        val legacyUsers = getLegacyLocalUsers(profileUserId)
        for (user in legacyUsers) {
            val existingUser = getUserByIdAndGroup(profileUserId, user.groupId)
            if (existingUser == null) {
                updateUserIdForLocalPlayer(user.id, user.groupId, profileUserId)
            } else {
                deleteUser(user)
            }
        }
    }

    // --- ATOMIC TRANSACTIONAL OPERATIONS (Task 1) ---

    @Transaction
    suspend fun updateGroupWithSync(group: Group, users: List<User>, syncEvent: SyncEvent) {
        updateGroup(group)
        users.forEach { insertUser(it) }
        insertLocalEventOrigin(LocalEventOrigin(syncEvent.eventId))
        insertSyncEvent(syncEvent)
    }

    /**
     * Atomically creates a trip and its initial sync event.
     */
    @Transaction
    suspend fun insertTripWithSync(group: Group, users: List<User>, syncEvent: SyncEvent) {
        insertGroup(group)
        users.forEach { insertUser(it) }
        insertLocalEventOrigin(LocalEventOrigin(syncEvent.eventId))
        insertSyncEvent(syncEvent)
    }

    /**
     * Atomically adds an expense and logs the sync event.
     */
    @Transaction
    suspend fun insertExpenseWithSync(expense: Expense, syncEvent: SyncEvent) {
        insertExpense(expense)
        insertLocalEventOrigin(LocalEventOrigin(syncEvent.eventId))
        insertSyncEvent(syncEvent)
    }

    /**
     * Atomically updates an expense and logs the sync event.
     */
    @Transaction
    suspend fun updateExpenseWithSync(expense: Expense, syncEvent: SyncEvent) {
        updateExpense(expense)
        insertLocalEventOrigin(LocalEventOrigin(syncEvent.eventId))
        insertSyncEvent(syncEvent)
    }

    /**
     * Atomically updates a user and logs the sync event.
     */
    @Transaction
    suspend fun updateUserWithSync(user: User, syncEvent: SyncEvent) {
        insertUser(user)
        insertLocalEventOrigin(LocalEventOrigin(syncEvent.eventId))
        insertSyncEvent(syncEvent)
    }

    // --- LOCAL ORIGIN & WEBRTC ACK OPERATIONS ---

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertLocalEventOrigin(origin: LocalEventOrigin)

    @Query("SELECT EXISTS(SELECT 1 FROM local_event_origins WHERE eventId = :eventId)")
    suspend fun isLocalEventOrigin(eventId: String): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertWebRtcAck(ack: WebRtcEventAck)

    @Query("SELECT EXISTS(SELECT 1 FROM webrtc_event_acks WHERE eventId = :eventId AND peerUid = :peerUid)")
    suspend fun isWebRtcAcked(eventId: String, peerUid: String): Boolean

    @Query("""
        SELECT e.* FROM sync_events e
        INNER JOIN local_event_origins o ON e.eventId = o.eventId
        WHERE e.groupId = :groupId
        AND NOT EXISTS (
            SELECT 1 FROM webrtc_event_acks a 
            WHERE a.eventId = e.eventId AND a.peerUid = :peerUid
        )
        ORDER BY e.createdAt ASC
    """)
    suspend fun getUnackedLocalWebRtcEvents(groupId: String, peerUid: String): List<SyncEvent>
}
