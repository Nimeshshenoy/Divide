package com.example.divide.sync.protocol

import com.example.divide.data.SyncEvent

object WebRtcMessageType {
    const val EVENT = "EVENT"
    const val ACK = "ACK"
}

/**
 * Top-level WebRTC DataChannel message wrapper for Divide sync events and ACKs.
 */
data class WebRtcSyncMessage(
    val type: String,               // "EVENT" or "ACK"
    val event: SyncEvent? = null,   // Populated when type == "EVENT"
    val eventId: String? = null,    // Populated when type == "ACK"
    val groupId: String? = null,    // Group ID associated with this event or ACK
    val senderUid: String? = null   // Firebase / Divide user ID of the sender
)
