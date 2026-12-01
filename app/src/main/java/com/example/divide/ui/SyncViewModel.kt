package com.example.divide.ui

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.divide.data.ExpenseDatabase
import com.example.divide.data.LocalRepository
import com.example.divide.sync.EventProcessor
import com.example.divide.sync.SyncProtocol
import com.example.divide.sync.SyncSession
import com.example.divide.sync.WebRtcPreferences
import com.example.divide.sync.WebRtcSessionConfig
import com.example.divide.sync.nearby.NearbyManager
import com.example.divide.sync.protocol.PaymentInfoResponsePayload
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.FirebaseDatabase
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

enum class SyncState { IDLE, ADVERTISING, DISCOVERING, CONNECTING, CONNECTED, DISCONNECTED, ERROR }

sealed class PaymentInfoState {
    object Idle : PaymentInfoState()
    object Requesting : PaymentInfoState()
    data class Success(val payload: PaymentInfoResponsePayload) : PaymentInfoState()
    data class Error(val message: String) : PaymentInfoState()
}

data class DiscoveredUser(val endpointId: String, val endpointName: String)

data class PendingConnection(
    val endpointId: String,
    val endpointName: String,
    val authDigits: String
)

class SyncViewModel(application: Application) : AndroidViewModel(application) {
    private val context = application.applicationContext
    private val dao = ExpenseDatabase.getDatabase(context).expenseDao()
    private val eventProcessor = EventProcessor(dao)

    private val _syncState = MutableStateFlow(SyncState.IDLE)
    val syncState: StateFlow<SyncState> = _syncState

    private val _discoveredUsers = MutableStateFlow<List<DiscoveredUser>>(emptyList())
    val discoveredUsers: StateFlow<List<DiscoveredUser>> = _discoveredUsers

    private val _pendingConnection = MutableStateFlow<PendingConnection?>(null)
    val pendingConnection: StateFlow<PendingConnection?> = _pendingConnection

    private val _connectedParticipant = MutableStateFlow<com.example.divide.data.User?>(null)
    val connectedParticipant: StateFlow<com.example.divide.data.User?> = _connectedParticipant

    private val _syncError = MutableStateFlow<String?>(null)
    val syncError: StateFlow<String?> = _syncError

    private val _paymentInfoState = MutableStateFlow<PaymentInfoState>(PaymentInfoState.Idle)
    val paymentInfoState: StateFlow<PaymentInfoState> = _paymentInfoState

    private val _adoptedGroupId = MutableStateFlow<String?>(null)
    val adoptedGroupId: StateFlow<String?> = _adoptedGroupId

    private val _webRtcRoomId = MutableStateFlow<String?>(null)
    val webRtcRoomId: StateFlow<String?> = _webRtcRoomId

    private var nearbyManager: NearbyManager? = null
    private var syncSession: SyncSession? = null
    private var paymentTimeoutJob: Job? = null
    private var isCreatingRoom = false

    private fun setupSync(groupId: String, isHost: Boolean, dualMode: Boolean = true) {
        val localUserId = LocalRepository.profile.value.userId
        val syncProtocol = SyncProtocol(
            dao = dao,
            eventProcessor = eventProcessor,
            localUserId = localUserId,
            getLocalProfile = { LocalRepository.profile.value }
        )
        val session = SyncSession(groupId, syncProtocol)
        session.onPaymentInfoResponse = { response ->
            paymentTimeoutJob?.cancel()
            _paymentInfoState.value = PaymentInfoState.Success(response)
        }
        session.onParticipantReceived = { user ->
            val targetGroupId = if (session.activeGroupId.isNotEmpty() && session.activeGroupId != "pending") {
                session.activeGroupId
            } else if (groupId.isNotEmpty() && groupId != "pending") {
                groupId
            } else {
                user.groupId
            }
            val userForTrip = user.copy(groupId = targetGroupId)
            _connectedParticipant.value = userForTrip
            LocalRepository.addUserToTrip(userForTrip)
        }
        session.onGroupIdAdopted = { adoptedGroupId ->
            Log.d("SyncViewModel", "Adopted groupId: $adoptedGroupId")
            _adoptedGroupId.value = adoptedGroupId
            LocalRepository.joinTrip(adoptedGroupId)
            ensureHostWebRtcRoomProvisioned(adoptedGroupId)
        }
        session.onHandoverReceived = { handover ->
            Log.d("SyncViewModel", "Received WEBRTC_HANDOVER over Nearby for room ${handover.roomId}")
            val config = WebRtcSessionConfig(
                roomId = handover.roomId,
                role = "GUEST",
                groupId = handover.groupId,
                hostUid = handover.hostUid
            )
            WebRtcPreferences.saveSession(context, config)
            autoConnectWebRtcIfSaved()
        }

        val manager = NearbyManager(
            context = context,
            localEndpointName = LocalRepository.profile.value.name,
            onMessageReceived = { endpointId, message ->
                session.onMessageReceived(endpointId, message)
            },
            onConnected = { endpointId ->
                _syncError.value = null
                _syncState.value = SyncState.CONNECTED
                _discoveredUsers.value = emptyList()
                _pendingConnection.value = null
                session.onConnected(endpointId)
                ensureHostWebRtcRoomProvisioned(session.activeGroupId)
            },
            onDisconnected = { endpointId ->
                session.onDisconnected(endpointId)
                _syncState.value = SyncState.DISCONNECTED
                _pendingConnection.value = null
            },
            onConnectionFailed = { message ->
                _syncState.value = SyncState.ERROR
                _syncError.value = message
                _pendingConnection.value = null
            },
            onEndpointDiscovered = { endpointId, endpointName ->
                val currentList = _discoveredUsers.value
                if (currentList.none { it.endpointId == endpointId }) {
                    _discoveredUsers.value = currentList + DiscoveredUser(endpointId, endpointName)
                }
            },
            onConnectionInitiated = { endpointId, endpointName, authDigits ->
                _pendingConnection.value = PendingConnection(endpointId, endpointName, authDigits)
            }
        )
        session.attachNearbyManager(manager)

        syncSession = session
        nearbyManager = manager

        if (dualMode) {
            _syncState.value = SyncState.DISCOVERING
            manager.startAdvertising()
            manager.startDiscovery()
        } else if (isHost) {
            _syncState.value = SyncState.ADVERTISING
            manager.startAdvertising()
        } else {
            _syncState.value = SyncState.DISCOVERING
            manager.startDiscovery()
        }

        ensureHostWebRtcRoomProvisioned(groupId)
    }

    fun ensureHostWebRtcRoomProvisioned(groupId: String) {
        if (groupId.isEmpty() || groupId == "pending") return
        val existingConfig = WebRtcPreferences.getSavedSessionForGroup(context, groupId)
        if (existingConfig != null && existingConfig.roomId.isNotBlank()) {
            syncSession?.sendWebRtcHandover(
                existingConfig.roomId,
                existingConfig.hostUid ?: LocalRepository.profile.value.userId
            )
            return
        }
        if (isCreatingRoom) return
        isCreatingRoom = true

        com.example.divide.sync.WebRtcManager.createSignalingRoom(
            onRoomCreated = { roomId ->
                isCreatingRoom = false
                val localUserId = LocalRepository.profile.value.userId
                val config = WebRtcSessionConfig(
                    roomId = roomId,
                    role = "HOST",
                    groupId = groupId,
                    hostUid = localUserId
                )
                WebRtcPreferences.saveSession(context, config)
                syncSession?.sendWebRtcHandover(roomId, localUserId)
            },
            onError = { error ->
                isCreatingRoom = false
                Log.d("SyncViewModel", "Background WebRTC room creation deferred: $error")
            }
        )
    }

    fun acceptPendingConnection() {
        val pending = _pendingConnection.value ?: return
        _pendingConnection.value = null
        nearbyManager?.acceptConnection(pending.endpointId)
    }

    fun rejectPendingConnection() {
        val pending = _pendingConnection.value ?: return
        _pendingConnection.value = null
        nearbyManager?.rejectConnection(pending.endpointId)
        _syncState.value = SyncState.IDLE
    }

    fun dismissDisconnectedState() {
        if (_syncState.value == SyncState.DISCONNECTED) {
            _syncState.value = SyncState.IDLE
        }
    }

    private fun attachWebRtcStateListener() {
        com.example.divide.sync.WebRtcManager.onWebRtcStateChanged = { state ->
            viewModelScope.launch {
                when (state) {
                    org.webrtc.DataChannel.State.CONNECTING -> {
                        _syncState.value = SyncState.CONNECTING
                    }
                    org.webrtc.DataChannel.State.OPEN -> {
                        _syncError.value = null
                        _syncState.value = SyncState.CONNECTED
                    }
                    org.webrtc.DataChannel.State.CLOSING, org.webrtc.DataChannel.State.CLOSED -> {
                        _syncState.value = SyncState.DISCONNECTED
                    }
                }
            }
        }
    }

    fun startHosting(groupId: String) {
        _connectedParticipant.value = null
        _adoptedGroupId.value = null
        _syncError.value = null
        _webRtcRoomId.value = null
        stopSync(userInitiated = false)

        _syncState.value = SyncState.CONNECTING
        attachWebRtcStateListener()

        val existingConfig = WebRtcPreferences.getSavedSessionForGroup(context, groupId)
        if (existingConfig != null && existingConfig.roomId.isNotBlank()) {
            _webRtcRoomId.value = existingConfig.roomId
            _syncState.value = SyncState.ADVERTISING
            com.example.divide.sync.WebRtcManager.startHost(
                roomId = existingConfig.roomId,
                groupId = groupId,
                dao = dao,
                eventProcessor = eventProcessor,
                localUserId = LocalRepository.profile.value.userId
            )
            return
        }

        com.example.divide.sync.WebRtcManager.createSignalingRoom(
            onRoomCreated = { roomId ->
                Log.d("SyncViewModel", "WebRTC Signaling room created: $roomId")
                _webRtcRoomId.value = roomId
                _syncState.value = SyncState.ADVERTISING

                val localUserId = LocalRepository.profile.value.userId
                WebRtcPreferences.saveSession(
                    context,
                    WebRtcSessionConfig(
                        roomId = roomId,
                        role = "HOST",
                        groupId = groupId,
                        hostUid = localUserId
                    )
                )

                com.example.divide.sync.WebRtcManager.startHost(
                    roomId = roomId,
                    groupId = groupId,
                    dao = dao,
                    eventProcessor = eventProcessor,
                    localUserId = localUserId
                )
            },
            onError = { errorMsg ->
                Log.e("SyncViewModel", "WebRTC room creation failed: $errorMsg")
                _syncError.value = errorMsg
                _syncState.value = SyncState.ERROR
            }
        )
    }

    fun startJoining(groupId: String) {
        startDualSync(groupId)
    }

    fun startDualSync(groupId: String) {
        _connectedParticipant.value = null
        _adoptedGroupId.value = null
        _syncError.value = null
        stopSync(userInitiated = false)
        setupSync(groupId, isHost = false, dualMode = true)
    }

    fun joinWebRtcRoom(groupId: String, roomId: String) {
        _connectedParticipant.value = null
        _adoptedGroupId.value = null
        _syncError.value = null
        stopSync(userInitiated = false)

        _syncState.value = SyncState.CONNECTING
        attachWebRtcStateListener()

        com.example.divide.sync.WebRtcManager.joinSignalingRoom(
            roomId = roomId,
            onJoined = { joinedRoomId, hostUid ->
                Log.d("SyncViewModel", "WebRTC Joined room: $joinedRoomId with host $hostUid")
                _adoptedGroupId.value = groupId
                LocalRepository.joinTrip(groupId)

                WebRtcPreferences.saveSession(
                    context,
                    WebRtcSessionConfig(
                        roomId = joinedRoomId,
                        role = "GUEST",
                        groupId = groupId,
                        hostUid = hostUid
                    )
                )

                com.example.divide.sync.WebRtcManager.startGuest(
                    roomId = joinedRoomId,
                    hostUid = hostUid,
                    groupId = groupId,
                    dao = dao,
                    eventProcessor = eventProcessor,
                    localUserId = LocalRepository.profile.value.userId
                )
            },
            onError = { errorMsg ->
                Log.e("SyncViewModel", "WebRTC Join failed: $errorMsg")
                _syncError.value = errorMsg
                _syncState.value = SyncState.ERROR
            }
        )
    }

    fun autoConnectWebRtcIfSaved() {
        val config = WebRtcPreferences.getSavedSession(context)
        if (config == null || config.roomId.isBlank() || config.role.isBlank() || config.groupId.isBlank()) {
            Log.d("SyncViewModel", "No valid WebRTC session saved for auto-connect")
            return
        }

        if (com.example.divide.sync.WebRtcManager.isConnectedOrConnecting()) {
            Log.d("SyncViewModel", "WebRTC is already connected or connecting. Skipping auto-connect.")
            return
        }

        viewModelScope.launch {
            if (LocalRepository.profile.value.userId.isEmpty()) {
                Log.d("SyncViewModel", "Waiting for profile initialization before auto-connect...")
                delay(500L)
            }

            val localUserId = LocalRepository.profile.value.userId
            if (localUserId.isEmpty()) {
                Log.w("SyncViewModel", "Profile not ready. Aborting auto-connect attempt.")
                return@launch
            }

            val currentUser = FirebaseAuth.getInstance().currentUser
            if (currentUser == null) {
                Log.d("SyncViewModel", "Firebase user not authenticated. Performing anonymous sign-in...")
                FirebaseAuth.getInstance()
                    .signInAnonymously()
                    .addOnSuccessListener { authResult ->
                        val uid = authResult.user?.uid
                        if (uid != null) {
                            performAutoConnectSession(config, localUserId)
                        }
                    }
                    .addOnFailureListener { e ->
                        Log.e("SyncViewModel", "Firebase auth failed during auto-connect: ${e.message}")
                        _syncState.value = SyncState.ERROR
                        _syncError.value = "Auth failed during auto-reconnect"
                    }
            } else {
                performAutoConnectSession(config, localUserId)
            }
        }
    }

    private fun performAutoConnectSession(config: WebRtcSessionConfig, localUserId: String) {
        if (com.example.divide.sync.WebRtcManager.isConnectedOrConnecting()) {
            return
        }

        Log.d("SyncViewModel", "Executing auto-connect WebRTC session for room: ${config.roomId}, role: ${config.role}")
        _connectedParticipant.value = null
        _adoptedGroupId.value = null
        _syncError.value = null
        _webRtcRoomId.value = config.roomId
        _syncState.value = SyncState.CONNECTING
        attachWebRtcStateListener()

        if (config.role == "HOST") {
            com.example.divide.sync.WebRtcManager.startHost(
                roomId = config.roomId,
                groupId = config.groupId,
                dao = dao,
                eventProcessor = eventProcessor,
                localUserId = localUserId
            )
        } else if (config.role == "GUEST") {
            val hostUid = config.hostUid
            if (hostUid.isNullOrBlank()) {
                Log.w("SyncViewModel", "Saved guest session missing hostUid. Clearing invalid session.")
                WebRtcPreferences.clearSessionForGroup(context, config.groupId)
                _syncState.value = SyncState.IDLE
                return
            }

            val database = FirebaseDatabase.getInstance(
                "https://divide-dac14-default-rtdb.asia-southeast1.firebasedatabase.app"
            ).reference

            database.child("rooms").child(config.roomId).get()
                .addOnSuccessListener { snapshot ->
                    if (!snapshot.exists()) {
                        Log.w("SyncViewModel", "Room ${config.roomId} no longer exists. Clearing saved session.")
                        WebRtcPreferences.clearSessionForGroup(context, config.groupId)
                        _syncState.value = SyncState.IDLE
                        _webRtcRoomId.value = null
                        return@addOnSuccessListener
                    }

                    LocalRepository.joinTrip(config.groupId)
                    com.example.divide.sync.WebRtcManager.startGuest(
                        roomId = config.roomId,
                        hostUid = hostUid,
                        groupId = config.groupId,
                        dao = dao,
                        eventProcessor = eventProcessor,
                        localUserId = localUserId
                    )
                }
                .addOnFailureListener { error ->
                    Log.e("SyncViewModel", "Failed to verify room existence: ${error.message}")
                    _syncState.value = SyncState.ERROR
                    _syncError.value = "Room verification failed"
                }
        }
    }

    fun joinNearbyTrip() {
        startJoining("pending")
    }

    fun startSearchingForFriends(groupId: String) {
        _connectedParticipant.value = null
        _adoptedGroupId.value = null
        _syncError.value = null
        stopSync(userInitiated = false)
        setupSync(groupId, isHost = false, dualMode = true)
    }

    fun inviteFriend(endpointId: String) {
        if (endpointId == "simulated_endpoint_id") {
            simulateTestDeviceConnection("pending")
            return
        }
        _syncState.value = SyncState.CONNECTING
        _syncError.value = null
        nearbyManager?.requestConnection(endpointId)
    }

    fun simulateTestDeviceConnection(groupId: String = "pending") {
        val simulatedUserId = "simulated_alex_101"
        val simulatedUser = com.example.divide.data.User(
            id = simulatedUserId,
            name = "Alex (Test Device)",
            groupId = groupId,
            isLocalPlayer = false,
            upiId = "alex@upi"
        )
        _syncError.value = null
        _syncState.value = SyncState.CONNECTED
        _discoveredUsers.value = emptyList()
        _connectedParticipant.value = simulatedUser
        LocalRepository.addUserToTrip(simulatedUser)
    }

    fun requestLivePaymentInfo(targetPayeeUserId: String, amountRupees: Double): Boolean {
        if (targetPayeeUserId == "simulated_alex_101") {
            _paymentInfoState.value = PaymentInfoState.Success(
                PaymentInfoResponsePayload(
                    requestId = "sim_req_1",
                    groupId = syncSession?.activeGroupId ?: "pending",
                    payeeUserId = "simulated_alex_101",
                    payeeName = "Alex (Test Device)",
                    upiId = "alex@upi",
                    amountRupees = amountRupees
                )
            )
            return true
        }
        val session = syncSession ?: return false
        paymentTimeoutJob?.cancel()
        _paymentInfoState.value = PaymentInfoState.Requesting
        val sent = session.requestPaymentInfo(targetPayeeUserId, amountRupees)
        if (!sent) {
            _paymentInfoState.value = PaymentInfoState.Error("No active peer connection")
        } else {
            paymentTimeoutJob = viewModelScope.launch {
                delay(5000L)
                if (_paymentInfoState.value is PaymentInfoState.Requesting) {
                    _paymentInfoState.value = PaymentInfoState.Error("Payment request timed out")
                }
            }
        }
        return sent
    }

    fun clearPaymentInfoState() {
        paymentTimeoutJob?.cancel()
        _paymentInfoState.value = PaymentInfoState.Idle
    }

    fun stopSync(userInitiated: Boolean = true) {
        Log.d("SyncViewModel", "Stopping sync (userInitiated=$userInitiated)...")
        paymentTimeoutJob?.cancel()
        nearbyManager?.disconnectAll()
        nearbyManager?.stopAdvertising()
        nearbyManager?.stopDiscovery()
        nearbyManager = null
        syncSession = null

        com.example.divide.sync.WebRtcManager.disconnect()

        if (userInitiated) {
            WebRtcPreferences.clearSession(context)
            _webRtcRoomId.value = null
        }

        _discoveredUsers.value = emptyList()
        _connectedParticipant.value = null
        _pendingConnection.value = null
        _adoptedGroupId.value = null
        _syncError.value = null
        _syncState.value = SyncState.IDLE
        _paymentInfoState.value = PaymentInfoState.Idle
    }

    override fun onCleared() {
        super.onCleared()
        stopSync(userInitiated = false)
    }
}
