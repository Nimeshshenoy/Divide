package com.example.divide.sync

import com.example.divide.data.LocalRepository
import com.example.divide.sync.nearby.NearbyManager
import com.example.divide.sync.protocol.MessageRouter
import com.example.divide.sync.protocol.NetworkMessage
import com.example.divide.sync.protocol.PaymentInfoResponsePayload
import com.example.divide.sync.protocol.WebRtcHandoverPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Represents ONE active synchronization session for ONE group.
 */
class SyncSession(
    private val groupId: String,
    private val syncProtocol: SyncProtocol
) {

    private lateinit var nearbyManager: NearbyManager
    private var lastConnectedEndpointId: String? = null

    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val acknowledgedEventIds = MutableStateFlow<Set<String>>(emptySet())
    private val sharedTripIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private var liveSyncJob: Job? = null

    var activeGroupId: String = groupId
        private set

    // Pending payment request correlation state
    private var pendingPaymentRequestId: String? = null
    private var pendingTargetPayeeUserId: String? = null

    var onPaymentInfoResponse: ((PaymentInfoResponsePayload) -> Unit)? = null
    var onParticipantReceived: ((com.example.divide.data.User) -> Unit)? = null
    var onGroupIdAdopted: ((String) -> Unit)? = null
    var onHandoverReceived: ((WebRtcHandoverPayload) -> Unit)? = null

    private val router =
        MessageRouter(
            syncProtocol = syncProtocol,
            expectedGroupId = groupId,
            onPaymentInfoResponseReceived = { response ->
                validateAndProcessPaymentResponse(response)
            },
            onParticipantReceived = { participant ->
                onParticipantReceived?.invoke(
                    com.example.divide.data.User(
                        id = participant.userId,
                        name = participant.name,
                        groupId = participant.groupId,
                        isLocalPlayer = false,
                        upiId = participant.upiId
                    )
                )
            },
            onGroupIdAdopted = { adoptedId ->
                activeGroupId = adoptedId
                sharedTripIds.add(adoptedId)
                onGroupIdAdopted?.invoke(adoptedId)
                lastConnectedEndpointId?.let { endpointId ->
                    startLiveEventSync(endpointId)
                }
            },
            onEventAckReceived = { ack ->
                acknowledgedEventIds.update { it + ack.eventIds }
            },
            onEventsReceived = { eventIds ->
                acknowledgedEventIds.update { it + eventIds }
            },
            onPeerKnownEventIdsReceived = { groupId, eventIds ->
                acknowledgedEventIds.update { it + eventIds }
            },
            onAllTripIdsReceived = { payload ->
                val localTripIds = syncProtocol.getAllLocalTripIds().toSet()
                val peerTripIds = payload.tripIds.toSet()
                val missingOnLocal = peerTripIds - localTripIds

                sharedTripIds.addAll(localTripIds intersect peerTripIds)
                sharedTripIds.addAll(peerTripIds)

                if (missingOnLocal.isNotEmpty()) {
                    val req = syncProtocol.createMissingTripsRequest(missingOnLocal.toList())
                    lastConnectedEndpointId?.let { ep -> nearbyManager.send(ep, req) }
                }

                for (sharedGroupId in sharedTripIds) {
                    if (sharedGroupId.isNotEmpty() && sharedGroupId != "pending") {
                        val eventIdsMsg = syncProtocol.createEventIdsMessage(sharedGroupId)
                        lastConnectedEndpointId?.let { ep -> nearbyManager.send(ep, eventIdsMsg) }
                    }
                }

                lastConnectedEndpointId?.let { ep -> startLiveEventSync(ep) }
                null
            },
            onRequestMissingTripsReceived = { request ->
                for (missingGroupId in request.missingTripIds) {
                    val addTripMsg = syncProtocol.createAddTripMessage(missingGroupId)
                    if (addTripMsg != null) {
                        lastConnectedEndpointId?.let { ep -> nearbyManager.send(ep, addTripMsg) }
                    }
                }
            },
            onWebRtcHandoverReceived = { handover ->
                onHandoverReceived?.invoke(handover)
            }
        )

    fun attachNearbyManager(
        manager: NearbyManager
    ) {
        nearbyManager = manager
    }

    suspend fun onMessageReceived(
        endpointId: String,
        message: NetworkMessage
    ) {
        val reply = router.handle(message)

        if (reply != null) {
            nearbyManager.send(
                endpointId,
                reply
            )
        }
    }

    fun onConnected(
        endpointId: String
    ) {
        lastConnectedEndpointId = endpointId

        if (activeGroupId.isNotEmpty() && activeGroupId != "pending") {
            LocalRepository.joinTrip(activeGroupId)
            sharedTripIds.add(activeGroupId)
        }

        sessionScope.launch {
            val allLocalTripIds = syncProtocol.getAllLocalTripIds()
            val allTripIdsMsg = syncProtocol.createAllTripIdsMessage(allLocalTripIds)
            nearbyManager.send(endpointId, allTripIdsMsg)
        }

        val hello = syncProtocol.createHello(activeGroupId)
        nearbyManager.send(endpointId, hello)

        nearbyManager.send(
            endpointId,
            syncProtocol.createParticipantMessage(activeGroupId)
        )

        if (activeGroupId.isNotEmpty() && activeGroupId != "pending") {
            sessionScope.launch {
                val addTripMsg = syncProtocol.createAddTripMessage(activeGroupId)
                if (addTripMsg != null) {
                    nearbyManager.send(endpointId, addTripMsg)
                }

                // Check and transmit WebRTC handover payload if host has saved config
                val ctx = nearbyManager.context
                val config = WebRtcPreferences.getSavedSessionForGroup(ctx, activeGroupId)
                if (config != null && config.roomId.isNotBlank()) {
                    val handoverMsg = syncProtocol.createWebRtcHandoverMessage(
                        roomId = config.roomId,
                        hostUid = config.hostUid ?: LocalRepository.profile.value.userId,
                        groupId = activeGroupId
                    )
                    nearbyManager.send(endpointId, handoverMsg)
                }
            }
        }

        startLiveEventSync(endpointId)
    }

    fun sendWebRtcHandover(roomId: String, hostUid: String) {
        val endpointId = lastConnectedEndpointId ?: return
        if (activeGroupId.isEmpty() || activeGroupId == "pending") return
        val handoverMsg = syncProtocol.createWebRtcHandoverMessage(
            roomId = roomId,
            hostUid = hostUid,
            groupId = activeGroupId
        )
        nearbyManager.send(endpointId, handoverMsg)
    }

    private fun startLiveEventSync(endpointId: String) {
        liveSyncJob?.cancel()
        liveSyncJob = sessionScope.launch {
            val allTripIds = (syncProtocol.getAllLocalTripIds() + sharedTripIds + activeGroupId)
                .filter { it.isNotEmpty() && it != "pending" }
                .distinct()

            for (gId in allTripIds) {
                launch {
                    val localEventsFlow = syncProtocol.getLocalSyncEventsFlowForGroup(gId)
                    val unackedEventsFlow = combine(localEventsFlow, acknowledgedEventIds) { events, ackedIds ->
                        events.filter { event -> event.eventId !in ackedIds }
                    }

                    val stateFlow = unackedEventsFlow.stateIn(this, SharingStarted.Eagerly, emptyList())

                    var retryCount = 0
                    var lastSentIds = emptySet<String>()

                    while (isActive) {
                        val currentUnacked = stateFlow.first { it.isNotEmpty() }
                        val currentIds = currentUnacked.map { it.eventId }.toSet()

                        if (currentIds != lastSentIds) {
                            retryCount = 0
                            lastSentIds = currentIds
                        }

                        val batchMsg = syncProtocol.createLiveEventBatchMessage(gId, currentUnacked)
                        val sent = nearbyManager.send(endpointId, batchMsg)

                        if (sent) {
                            val backoff = if (retryCount < 5) 3000L else 10000L
                            retryCount++

                            withTimeoutOrNull(backoff) {
                                stateFlow.first { events ->
                                    val newIds = events.map { it.eventId }.toSet()
                                    (newIds - currentIds).isNotEmpty()
                                }
                            }
                        } else {
                            delay(5000L)
                        }
                    }
                }
            }
        }
    }

    fun onDisconnected(
        endpointId: String
    ) {
        if (lastConnectedEndpointId == endpointId) {
            lastConnectedEndpointId = null
            liveSyncJob?.cancel()
            liveSyncJob = null
            acknowledgedEventIds.value = emptySet()
            sharedTripIds.clear()
            clearPendingPaymentRequest()
        }
    }

    fun requestPaymentInfo(
        targetPayeeUserId: String,
        amountRupees: Double
    ): Boolean {
        val endpointId = lastConnectedEndpointId ?: return false
        val (requestId, requestMsg) = syncProtocol.createPaymentInfoRequest(
            groupId = activeGroupId,
            targetPayeeUserId = targetPayeeUserId,
            amountRupees = amountRupees
        )
        val sent = nearbyManager.send(endpointId, requestMsg)
        if (sent) {
            pendingPaymentRequestId = requestId
            pendingTargetPayeeUserId = targetPayeeUserId
        }
        return sent
    }

    fun clearPendingPaymentRequest() {
        pendingPaymentRequestId = null
        pendingTargetPayeeUserId = null
    }

    private fun validateAndProcessPaymentResponse(response: PaymentInfoResponsePayload): Boolean {
        if (pendingPaymentRequestId != null && response.requestId != pendingPaymentRequestId) {
            return false
        }
        if (pendingTargetPayeeUserId != null && response.payeeUserId != pendingTargetPayeeUserId) {
            return false
        }
        onPaymentInfoResponse?.invoke(response)
        clearPendingPaymentRequest()
        return true
    }
}
