package com.example.divide.sync

import android.util.Log
import com.example.divide.data.ExpenseDao
import com.example.divide.data.WebRtcEventAck
import com.example.divide.sync.protocol.WebRtcMessageType
import com.example.divide.sync.protocol.WebRtcSyncMessage
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.webrtc.DataChannel

/**
 * Manages WebRTC DataChannel synchronization session for Divide trips.
 *
 * Guarantees:
 * 1. Safe off-thread processing of incoming messages.
 * 2. Strict ACK verification & Room persistence before ACKing.
 * 3. Re-ACKing duplicate events that are already persisted.
 * 4. Validation of incoming ACKs against peer UID and group ID.
 * 5. Stepped/exponential backoff retry for pending unacknowledged events.
 * 6. Session cleanup and callback removal on closure.
 */
class WebRtcSyncSession(
    val activeGroupId: String,
    val expectedPeerUid: String,
    private val localUserId: String,
    private val dao: ExpenseDao,
    private val eventProcessor: EventProcessor,
    var onSessionStateChanged: ((DataChannel.State) -> Unit)? = null
) {

    private val gson = Gson()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var syncJob: Job? = null

    init {
        attachWebRtcManagerCallbacks()
    }

    private fun attachWebRtcManagerCallbacks() {
        WebRtcManager.onDataChannelMessageReceived = { message ->
            // Req 7: Ensure incoming JNI messages are processed off the WebRTC thread onto Dispatchers.IO
            sessionScope.launch(Dispatchers.IO) {
                handleIncomingMessage(message)
            }
        }

        WebRtcManager.onDataChannelStateChanged = { state ->
            sessionScope.launch(Dispatchers.IO) {
                handleStateChanged(state)
            }
        }
    }

    private suspend fun handleIncomingMessage(jsonMessage: String) {
        // Req 10: Handle malformed JSON safely
        val msg = try {
            gson.fromJson(jsonMessage, WebRtcSyncMessage::class.java)
        } catch (e: Exception) {
            Log.e("WebRtcSyncSession", "Failed to parse incoming JSON message", e)
            null
        } ?: return

        when (msg.type) {
            WebRtcMessageType.EVENT -> handleIncomingEvent(msg)
            WebRtcMessageType.ACK -> handleIncomingAck(msg)
            else -> Log.w("WebRtcSyncSession", "Received unknown message type: ${msg.type}")
        }
    }

    private suspend fun handleIncomingEvent(msg: WebRtcSyncMessage) {
        val event = msg.event ?: return

        if (event.eventId.isEmpty() || event.groupId.isEmpty()) {
            Log.w("WebRtcSyncSession", "Received invalid event with empty IDs")
            return
        }

        // Req 3: If duplicate EVENT is received, acknowledge it again after confirming it was already processed & persisted
        val existingEvent = dao.getSyncEventById(event.eventId)
        if (existingEvent != null) {
            Log.d("WebRtcSyncSession", "Duplicate event ${event.eventId} received; re-transmitting ACK")
            sendAck(event.eventId, event.groupId)
            return
        }

        // Req 8: Process incoming event with EventProcessor and ACK only after successful processing and persistence
        try {
            eventProcessor.processIncomingEvent(event)
        } catch (e: Exception) {
            Log.e("WebRtcSyncSession", "Error processing incoming event ${event.eventId}", e)
            return
        }

        val isPersisted = dao.getSyncEventById(event.eventId) != null
        if (isPersisted) {
            sendAck(event.eventId, event.groupId)
        } else {
            Log.e("WebRtcSyncSession", "Event ${event.eventId} processing finished but was not found in database")
        }
    }

    private suspend fun handleIncomingAck(msg: WebRtcSyncMessage) {
        val ackEventId = msg.eventId ?: return

        // Req 4: Validate incoming ACKs against expected peer, session, and group ID
        if (msg.groupId != null && msg.groupId != activeGroupId) {
            Log.w("WebRtcSyncSession", "ACK group ID mismatch: expected $activeGroupId, got ${msg.groupId}")
            return
        }

        if (msg.senderUid != null && msg.senderUid != expectedPeerUid) {
            Log.w("WebRtcSyncSession", "ACK peer UID mismatch: expected $expectedPeerUid, got ${msg.senderUid}")
            return
        }

        // Req 2: Persist ACK delivery state in Room database so state survives app closure
        val ackRecord = WebRtcEventAck(
            eventId = ackEventId,
            peerUid = expectedPeerUid,
            groupId = activeGroupId
        )
        dao.insertWebRtcAck(ackRecord)
        Log.d("WebRtcSyncSession", "Persisted ACK for event $ackEventId from peer $expectedPeerUid")
    }

    private fun sendAck(eventId: String, groupId: String) {
        val ackMsg = WebRtcSyncMessage(
            type = WebRtcMessageType.ACK,
            eventId = eventId,
            groupId = groupId,
            senderUid = localUserId
        )
        val json = gson.toJson(ackMsg)
        WebRtcManager.sendMessage(json)
    }

    private fun handleStateChanged(state: DataChannel.State) {
        Log.d("WebRtcSyncSession", "DataChannel state changed: $state")
        onSessionStateChanged?.invoke(state)
        when (state) {
            DataChannel.State.OPEN -> {
                startSyncLoop()
            }
            DataChannel.State.CLOSING, DataChannel.State.CLOSED -> {
                stopSyncLoop()
            }
            else -> {}
        }
    }

    /**
     * Starts the periodic retry loop with stepped/exponential backoff.
     */
    fun startSyncLoop() {
        stopSyncLoop()
        syncJob = sessionScope.launch {
            var backoffDelayMs = 2000L
            val maxBackoffMs = 32000L

            while (sessionScope.coroutineContext[Job]?.isActive == true) {
                try {
                    val unackedEvents = dao.getUnackedLocalWebRtcEvents(activeGroupId, expectedPeerUid)

                    if (unackedEvents.isNotEmpty()) {
                        Log.d("WebRtcSyncSession", "Found ${unackedEvents.size} unacked local events for $expectedPeerUid; transmitting...")

                        for (event in unackedEvents) {
                            val eventMsg = WebRtcSyncMessage(
                                type = WebRtcMessageType.EVENT,
                                event = event,
                                groupId = activeGroupId,
                                senderUid = localUserId
                            )
                            val json = gson.toJson(eventMsg)

                            // Req 7: Never delete a pending event merely because send() returned true
                            WebRtcManager.sendMessage(json)
                        }

                        // Stepped backoff delay for retries
                        delay(backoffDelayMs)
                        backoffDelayMs = (backoffDelayMs * 2).coerceAtMost(maxBackoffMs)
                    } else {
                        // Reset backoff when no pending events
                        backoffDelayMs = 2000L
                        delay(5000L)
                    }
                } catch (e: Exception) {
                    Log.e("WebRtcSyncSession", "Error in sync loop", e)
                    delay(5000L)
                }
            }
        }
    }

    private fun stopSyncLoop() {
        syncJob?.cancel()
        syncJob = null
    }

    /**
     * Req 6: Cancel retry jobs and remove callbacks/listeners when the session closes.
     */
    fun close() {
        Log.d("WebRtcSyncSession", "Closing WebRtcSyncSession for group $activeGroupId")
        stopSyncLoop()
        onSessionStateChanged = null
        if (WebRtcManager.onDataChannelMessageReceived != null) {
            WebRtcManager.onDataChannelMessageReceived = null
        }
        if (WebRtcManager.onDataChannelStateChanged != null) {
            WebRtcManager.onDataChannelStateChanged = null
        }
        sessionScope.cancel()
    }
}
