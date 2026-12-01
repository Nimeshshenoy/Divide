package com.example.divide.sync

import android.content.Context
import android.util.Log
import org.webrtc.DataChannel
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.MediaConstraints
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.IceCandidate
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.ValueEventListener
import com.google.firebase.database.ChildEventListener
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

object WebRtcManager {

    private var peerConnection: PeerConnection? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var dataChannel: DataChannel? = null
    var syncSession: WebRtcSyncSession? = null
    var onWebRtcStateChanged: ((DataChannel.State) -> Unit)? = null

    private val pendingIceCandidates = mutableListOf<IceCandidate>()
    private var remoteDescriptionSet = false
    private var currentRoomId: String? = null
    private var currentPhoneRole: String? = null
    private var currentSessionId: String? = null

    private var offerRef: com.google.firebase.database.DatabaseReference? = null
    private var offerListener: ValueEventListener? = null

    private var answerRef: com.google.firebase.database.DatabaseReference? = null
    private var answerListener: ValueEventListener? = null

    private var iceRef: com.google.firebase.database.DatabaseReference? = null
    private var iceListener: ChildEventListener? = null

    private var guestRef: com.google.firebase.database.DatabaseReference? = null
    private var guestListener: ValueEventListener? = null

    private val scope = CoroutineScope(Dispatchers.Main)
    private var timeoutJob: Job? = null

    fun initialize(context: Context) {
        if (peerConnectionFactory != null) return

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions
                .builder(context.applicationContext)
                .createInitializationOptions()
        )

        peerConnectionFactory =
            PeerConnectionFactory.builder()
                .createPeerConnectionFactory()

        Log.d("DivideWebRTC", "PeerConnectionFactory initialized")
    }

    fun isConnectedOrConnecting(): Boolean {
        val dcState = dataChannel?.state()
        if (dcState == DataChannel.State.OPEN || dcState == DataChannel.State.CONNECTING) {
            return true
        }
        val iceState = peerConnection?.iceConnectionState()
        if (iceState == PeerConnection.IceConnectionState.CONNECTED ||
            iceState == PeerConnection.IceConnectionState.COMPLETED ||
            iceState == PeerConnection.IceConnectionState.CHECKING) {
            return true
        }
        return false
    }

    fun resetConnection(force: Boolean = false) {
        if (!force && dataChannel?.state() == DataChannel.State.OPEN) {
            Log.d("DivideWebRTC", "Connection is OPEN and active. Skipping reset.")
            return
        }

        timeoutJob?.cancel()
        timeoutJob = null

        syncSession?.close()
        syncSession = null

        dataChannel?.close()
        dataChannel?.dispose()
        dataChannel = null

        peerConnection?.close()
        peerConnection?.dispose()
        peerConnection = null

        remoteDescriptionSet = false
        pendingIceCandidates.clear()

        currentSessionId = null

        offerListener?.let { offerRef?.removeEventListener(it) }
        offerListener = null
        offerRef = null

        answerListener?.let { answerRef?.removeEventListener(it) }
        answerListener = null
        answerRef = null

        iceListener?.let { iceRef?.removeEventListener(it) }
        iceListener = null
        iceRef = null

        guestListener?.let { guestRef?.removeEventListener(it) }
        guestListener = null
        guestRef = null

        Log.d("DivideWebRTC", "WebRTC connection reset and listeners detached")
    }

    fun disconnect() {
        resetConnection(force = true)
        currentRoomId = null
        currentPhoneRole = null
        onWebRtcStateChanged = null
        Log.d("DivideWebRTC", "WebRTC fully disconnected")
    }

    private fun startConnectionTimeout() {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(20000L) // 20 second connection timeout
            if (dataChannel?.state() != DataChannel.State.OPEN) {
                Log.w("DivideWebRTC", "Connection timed out after 20s in non-OPEN state")
                onWebRtcStateChanged?.invoke(DataChannel.State.CLOSED)
                resetConnection(force = true)
            }
        }
    }

    fun createPeerConnection(
        roomId: String,
        phoneRole: String
    ): PeerConnection? {
        currentRoomId = roomId
        currentPhoneRole = phoneRole

        val iceServers = listOf(
            PeerConnection.IceServer
                .builder("stun:stun.l.google.com:19302")
                .createIceServer()
        )

        val configuration = PeerConnection.RTCConfiguration(iceServers)

        val factory = peerConnectionFactory ?: return null

        peerConnection = factory.createPeerConnection(
            configuration,
            object : PeerConnection.Observer {

                override fun onSignalingChange(state: PeerConnection.SignalingState) {}

                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                    Log.d("DivideWebRTC", "ICE state: $state")
                    if (state == PeerConnection.IceConnectionState.FAILED ||
                        state == PeerConnection.IceConnectionState.DISCONNECTED) {
                        onWebRtcStateChanged?.invoke(DataChannel.State.CLOSED)
                    }
                }

                override fun onIceConnectionReceivingChange(receiving: Boolean) {}

                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}

                override fun onIceCandidate(candidate: IceCandidate) {
                    val uid = FirebaseAuth.getInstance().currentUser?.uid

                    if (uid == null) {
                        Log.e("DivideWebRTC", "Cannot publish ICE: no Firebase UID")
                        return
                    }

                    val sessionId = currentSessionId ?: return
                    publishIceCandidate(
                        roomId = roomId,
                        senderUid = uid,
                        candidate = candidate,
                        sessionId = sessionId
                    )
                }

                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}

                override fun onAddStream(stream: org.webrtc.MediaStream) {}

                override fun onRemoveStream(stream: org.webrtc.MediaStream) {}

                override fun onDataChannel(channel: DataChannel) {
                    dataChannel = channel
                    observeDataChannel(channel)
                    Log.d("DivideWebRTC", "Remote DataChannel received")
                }

                override fun onRenegotiationNeeded() {}

                override fun onAddTrack(
                    receiver: org.webrtc.RtpReceiver,
                    streams: Array<out org.webrtc.MediaStream>
                ) {}
            }
        )

        Log.d("DivideWebRTC", "PeerConnection created")
        return peerConnection
    }

    fun createDataChannel() {
        val connection = peerConnection ?: return

        dataChannel = connection.createDataChannel(
            "divide-sync",
            DataChannel.Init()
        )

        dataChannel?.let { observeDataChannel(it) }

        Log.d("DivideWebRTC", "DataChannel created")
    }

    var onDataChannelMessageReceived: ((String) -> Unit)? = null
    var onDataChannelStateChanged: ((DataChannel.State) -> Unit)? = null

    private fun observeDataChannel(channel: DataChannel) {
        channel.registerObserver(object : DataChannel.Observer {

            override fun onBufferedAmountChange(previousAmount: Long) {}

            override fun onStateChange() {
                val state = channel.state()
                Log.d("DivideWebRTC", "DataChannel state: $state")
                if (state == DataChannel.State.OPEN) {
                    timeoutJob?.cancel()
                    timeoutJob = null
                }
                onDataChannelStateChanged?.invoke(state)
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)

                val message = String(bytes, Charsets.UTF_8)
                Log.d("DivideWebRTC", "Received: $message")
                onDataChannelMessageReceived?.invoke(message)
            }
        })
    }

    fun sendMessage(message: String): Boolean {
        val channel = dataChannel ?: return false

        if (channel.state() != DataChannel.State.OPEN) {
            Log.d("DivideWebRTC", "Channel is not open")
            return false
        }

        val buffer = DataChannel.Buffer(
            java.nio.ByteBuffer.wrap(message.toByteArray(Charsets.UTF_8)),
            false
        )

        return channel.send(buffer)
    }

    fun createOffer(onOfferCreated: (String) -> Unit) {
        val connection = peerConnection ?: return

        connection.createOffer(
            object : SdpObserver {

                override fun onCreateSuccess(description: SessionDescription?) {
                    if (description == null) return

                    connection.setLocalDescription(
                        object : SdpObserver {
                            override fun onSetSuccess() {
                                Log.d("DivideWebRTC", "Local offer saved")
                                onOfferCreated(description.description)
                            }

                            override fun onSetFailure(error: String?) {
                                Log.e("DivideWebRTC", "Set offer failed: $error")
                            }

                            override fun onCreateSuccess(description: SessionDescription?) {}
                            override fun onCreateFailure(error: String?) {}
                        },
                        description
                    )
                }

                override fun onCreateFailure(error: String?) {
                    Log.e("DivideWebRTC", "Offer creation failed: $error")
                }

                override fun onSetSuccess() {}
                override fun onSetFailure(error: String?) {}
            },
            MediaConstraints()
        )
    }

    fun acceptOfferAndCreateAnswer(
        offerSdp: String,
        onAnswerCreated: (String) -> Unit
    ) {
        val connection = peerConnection ?: return

        val offer = SessionDescription(
            SessionDescription.Type.OFFER,
            offerSdp
        )

        connection.setRemoteDescription(
            object : SdpObserver {
                override fun onSetSuccess() {
                    processPendingIceCandidates()
                    Log.d("DivideWebRTC", "Remote offer accepted")

                    connection.createAnswer(
                        object : SdpObserver {
                            override fun onCreateSuccess(description: SessionDescription?) {
                                if (description == null) return

                                connection.setLocalDescription(
                                    object : SdpObserver {
                                        override fun onSetSuccess() {
                                            Log.d("DivideWebRTC", "Local answer saved")
                                            onAnswerCreated(description.description)
                                        }

                                        override fun onSetFailure(error: String?) {
                                            Log.e("DivideWebRTC", "Set answer failed: $error")
                                        }

                                        override fun onCreateSuccess(description: SessionDescription?) {}
                                        override fun onCreateFailure(error: String?) {}
                                    },
                                    description
                                )
                            }

                            override fun onCreateFailure(error: String?) {
                                Log.e("DivideWebRTC", "Answer creation failed: $error")
                            }

                            override fun onSetSuccess() {}
                            override fun onSetFailure(error: String?) {}
                        },
                        MediaConstraints()
                    )
                }

                override fun onSetFailure(error: String?) {
                    Log.e("DivideWebRTC", "Accept offer failed: $error")
                }

                override fun onCreateSuccess(description: SessionDescription?) {}
                override fun onCreateFailure(error: String?) {}
            },
            offer
        )
    }

    fun acceptAnswer(answerSdp: String) {
        val connection = peerConnection ?: return

        val answer = SessionDescription(
            SessionDescription.Type.ANSWER,
            answerSdp
        )

        connection.setRemoteDescription(
            object : SdpObserver {

                override fun onSetSuccess() {
                    processPendingIceCandidates()
                    Log.d("DivideWebRTC", "Remote answer accepted")
                }

                override fun onSetFailure(error: String?) {
                    Log.e("DivideWebRTC", "Accept answer failed: $error")
                }

                override fun onCreateSuccess(description: SessionDescription?) {}
                override fun onCreateFailure(error: String?) {}
            },
            answer
        )
    }

    fun addRemoteIceCandidate(candidate: IceCandidate) {
        val connection = peerConnection ?: return

        synchronized(pendingIceCandidates) {
            if (remoteDescriptionSet) {
                connection.addIceCandidate(candidate)
                Log.d("DivideWebRTC", "ICE candidate added")
            } else {
                pendingIceCandidates.add(candidate)
                Log.d("DivideWebRTC", "ICE candidate queued")
            }
        }
    }

    private fun processPendingIceCandidates() {
        val connection = peerConnection ?: return

        synchronized(pendingIceCandidates) {
            remoteDescriptionSet = true

            pendingIceCandidates.forEach { candidate ->
                connection.addIceCandidate(candidate)
                Log.d("DivideWebRTC", "Queued ICE candidate added")
            }

            pendingIceCandidates.clear()
        }
    }

    fun convertCandidate(candidate: IceCandidate): IceCandidateMessage {
        return IceCandidateMessage(
            sdpMid = candidate.sdpMid,
            sdpMLineIndex = candidate.sdpMLineIndex,
            sdp = candidate.sdp
        )
    }

    fun reconstructCandidate(message: IceCandidateMessage): IceCandidate {
        return IceCandidate(
            message.sdpMid,
            message.sdpMLineIndex,
            message.sdp
        )
    }

    fun publishOffer(roomId: String, offerSdp: String, sessionId: String) {
        val offerData = mapOf(
            "type" to "offer",
            "sdp" to offerSdp,
            "sessionId" to sessionId
        )

        val offerRef = FirebaseDatabase
            .getInstance("https://divide-dac14-default-rtdb.asia-southeast1.firebasedatabase.app")
            .reference
            .child("rooms")
            .child(roomId)
            .child("offer")

        offerRef.setValue(offerData)
            .addOnSuccessListener {
                Log.d("DivideWebRTC", "Offer published to Firebase (sessionId=$sessionId)")
            }
            .addOnFailureListener { error ->
                Log.e("DivideWebRTC", "Offer upload failed", error)
            }
    }

    fun listenForOffer(roomId: String) {
        if (offerListener != null) return

        offerRef = FirebaseDatabase
            .getInstance("https://divide-dac14-default-rtdb.asia-southeast1.firebasedatabase.app")
            .reference
            .child("rooms")
            .child(roomId)
            .child("offer")

        offerListener = object : ValueEventListener {

            override fun onDataChange(snapshot: DataSnapshot) {
                val offerSdp = snapshot.child("sdp").getValue(String::class.java)
                val offerSessionId = snapshot.child("sessionId").getValue(String::class.java)

                if (offerSdp == null) {
                    Log.e("DivideWebRTC", "Offer SDP missing")
                    return
                }

                if (offerSessionId != null && offerSessionId == currentSessionId && peerConnection != null) {
                    Log.d("DivideWebRTC", "Offer for active sessionId $currentSessionId already handled")
                    return
                }

                if (offerSessionId != null) {
                    currentSessionId = offerSessionId
                }

                Log.d("DivideWebRTC", "New offer received (sessionId=$offerSessionId)")

                if (peerConnection == null) {
                    createPeerConnection(roomId, "phoneB")
                }

                acceptOfferAndCreateAnswer(offerSdp) { answerSdp ->
                    val sessionId = currentSessionId ?: ""
                    publishAnswer(roomId, answerSdp, sessionId)
                }
            }

            override fun onCancelled(error: DatabaseError) {
                Log.e("DivideWebRTC", "Offer listener failed", error.toException())
            }
        }
        offerRef?.addValueEventListener(offerListener!!)
    }

    fun publishAnswer(roomId: String, answerSdp: String, sessionId: String) {
        val answerData = mapOf(
            "type" to "answer",
            "sdp" to answerSdp,
            "sessionId" to sessionId
        )

        val answerRef = FirebaseDatabase
            .getInstance("https://divide-dac14-default-rtdb.asia-southeast1.firebasedatabase.app")
            .reference
            .child("rooms")
            .child(roomId)
            .child("answer")

        answerRef.setValue(answerData)
            .addOnSuccessListener {
                Log.d("DivideWebRTC", "Answer published to Firebase (sessionId=$sessionId)")
            }
            .addOnFailureListener { error ->
                Log.e("DivideWebRTC", "Answer upload failed", error)
            }
    }

    fun listenForAnswer(roomId: String) {
        if (answerListener != null) return

        answerRef = FirebaseDatabase
            .getInstance("https://divide-dac14-default-rtdb.asia-southeast1.firebasedatabase.app")
            .reference
            .child("rooms")
            .child(roomId)
            .child("answer")

        answerListener = object : ValueEventListener {

            override fun onDataChange(snapshot: DataSnapshot) {
                val answerSdp = snapshot.child("sdp").getValue(String::class.java)
                val answerSessionId = snapshot.child("sessionId").getValue(String::class.java)

                if (answerSdp == null) return

                if (answerSessionId != null && currentSessionId != null && answerSessionId != currentSessionId) {
                    Log.w("DivideWebRTC", "Ignoring answer for mismatching sessionId: got $answerSessionId, expected $currentSessionId")
                    return
                }

                Log.d("DivideWebRTC", "Answer received for sessionId: $answerSessionId")
                acceptAnswer(answerSdp)
            }

            override fun onCancelled(error: DatabaseError) {
                Log.e("DivideWebRTC", "Answer listener failed", error.toException())
            }
        }
        answerRef?.addValueEventListener(answerListener!!)
    }

    private fun publishIceCandidate(
        roomId: String,
        senderUid: String,
        candidate: IceCandidate,
        sessionId: String
    ) {
        val database = FirebaseDatabase.getInstance(
            "https://divide-dac14-default-rtdb.asia-southeast1.firebasedatabase.app"
        ).reference

        val candidateData = mapOf(
            "sdpMid" to candidate.sdpMid,
            "sdpMLineIndex" to candidate.sdpMLineIndex,
            "sdp" to candidate.sdp,
            "sessionId" to sessionId
        )

        database
            .child("rooms")
            .child(roomId)
            .child("candidates")
            .child(senderUid)
            .push()
            .setValue(candidateData)
            .addOnFailureListener {
                Log.e("DivideWebRTC", "Failed to publish ICE candidate", it)
            }
    }

    private fun listenForIceCandidates(
        roomId: String,
        remoteUid: String
    ) {
        if (iceListener != null) return

        iceRef = FirebaseDatabase.getInstance(
            "https://divide-dac14-default-rtdb.asia-southeast1.firebasedatabase.app"
        ).reference
            .child("rooms")
            .child(roomId)
            .child("candidates")
            .child(remoteUid)

        iceListener = object : ChildEventListener {

            override fun onChildAdded(
                snapshot: DataSnapshot,
                previousChildName: String?
            ) {
                val sdpMid = snapshot.child("sdpMid").getValue(String::class.java)
                val sdpMLineIndex = snapshot.child("sdpMLineIndex").getValue(Int::class.java)
                val sdp = snapshot.child("sdp").getValue(String::class.java)
                val candidateSessionId = snapshot.child("sessionId").getValue(String::class.java)

                if (candidateSessionId != null && currentSessionId != null && candidateSessionId != currentSessionId) {
                    Log.d("DivideWebRTC", "Ignoring ICE candidate from previous session $candidateSessionId")
                    return
                }

                if (sdpMid != null && sdpMLineIndex != null && sdp != null) {
                    addRemoteIceCandidate(
                        IceCandidate(
                            sdpMid,
                            sdpMLineIndex,
                            sdp
                        )
                    )
                }
            }

            override fun onChildChanged(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onChildRemoved(snapshot: DataSnapshot) {}
            override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) {}

            override fun onCancelled(error: DatabaseError) {
                Log.e("DivideWebRTC", "ICE listener cancelled: ${error.message}")
            }
        }
        iceRef?.addChildEventListener(iceListener!!)
    }

    fun createSignalingRoom(
        onRoomCreated: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid

        if (uid == null) {
            Log.e("DivideWebRTC", "Not authenticated")
            onError("Not authenticated with Firebase. Please try again.")
            return
        }

        val database = FirebaseDatabase.getInstance(
            "https://divide-dac14-default-rtdb.asia-southeast1.firebasedatabase.app"
        ).reference

        val roomRef = database.child("rooms").push()
        val roomId = roomRef.key
        if (roomId == null) {
            onError("Failed to generate Room ID.")
            return
        }

        val roomData = mapOf(
            "createdBy" to uid,
            "host" to uid,
            "status" to "waiting"
        )

        roomRef.setValue(roomData)
            .addOnSuccessListener {
                Log.d("DivideWebRTC", "Room created: $roomId")
                onRoomCreated(roomId)
            }
            .addOnFailureListener { error ->
                Log.e("DivideWebRTC", "Failed to create room", error)
                onError("Failed to create room: ${error.message}")
            }
    }

    fun joinSignalingRoom(
        roomId: String,
        onJoined: (String, String) -> Unit,
        onError: (String) -> Unit
    ) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid

        if (uid == null) {
            onError("Not authenticated")
            return
        }

        val database = FirebaseDatabase.getInstance(
            "https://divide-dac14-default-rtdb.asia-southeast1.firebasedatabase.app"
        ).reference

        val roomRef = database.child("rooms").child(roomId)
        val guestRef = roomRef.child("guest")

        guestRef.setValue(uid)
            .addOnSuccessListener {
                Log.d("DivideWebRTC", "Joined room as guest: $roomId")

                roomRef.child("host").get().addOnSuccessListener { snapshot ->
                    val hostUid = snapshot.getValue(String::class.java)
                    if (hostUid != null) {
                        onJoined(roomId, hostUid)
                    } else {
                        onError("Room exists but host is missing")
                    }
                }.addOnFailureListener {
                    onError("Failed to read host UID: ${it.message}")
                }
            }
            .addOnFailureListener {
                onError("Failed to join room (Room is full or invalid)")
            }
    }

    fun startHost(
        roomId: String,
        groupId: String,
        dao: com.example.divide.data.ExpenseDao,
        eventProcessor: EventProcessor,
        localUserId: String
    ) {
        resetConnection(force = true)

        val newSessionId = UUID.randomUUID().toString()
        currentSessionId = newSessionId
        startConnectionTimeout()

        createPeerConnection(roomId, "phoneA")
        createDataChannel()

        listenForAnswer(roomId)

        createOffer { offerSdp ->
            publishOffer(roomId, offerSdp, newSessionId)
        }

        if (guestListener != null) return
        guestRef = FirebaseDatabase.getInstance(
            "https://divide-dac14-default-rtdb.asia-southeast1.firebasedatabase.app"
        ).reference.child("rooms").child(roomId).child("guest")

        guestListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val guestUid = snapshot.getValue(String::class.java)
                if (guestUid != null) {
                    Log.d("DivideWebRTC", "Guest joined with UID: $guestUid")

                    if (syncSession == null) {
                        syncSession = WebRtcSyncSession(
                            activeGroupId = groupId,
                            expectedPeerUid = guestUid,
                            localUserId = localUserId,
                            dao = dao,
                            eventProcessor = eventProcessor,
                            onSessionStateChanged = { state ->
                                onWebRtcStateChanged?.invoke(state)
                            }
                        )
                    }

                    listenForIceCandidates(roomId, guestUid)
                    guestListener?.let { guestRef?.removeEventListener(it) }
                    guestListener = null
                }
            }

            override fun onCancelled(error: DatabaseError) {
                Log.e("DivideWebRTC", "Guest listener failed", error.toException())
            }
        }
        guestRef?.addValueEventListener(guestListener!!)

        Log.d("DivideWebRTC", "Host started for room: $roomId (sessionId=$newSessionId)")
    }

    fun startGuest(
        roomId: String,
        hostUid: String,
        groupId: String,
        dao: com.example.divide.data.ExpenseDao,
        eventProcessor: EventProcessor,
        localUserId: String
    ) {
        resetConnection(force = true)

        startConnectionTimeout()

        syncSession = WebRtcSyncSession(
            activeGroupId = groupId,
            expectedPeerUid = hostUid,
            localUserId = localUserId,
            dao = dao,
            eventProcessor = eventProcessor,
            onSessionStateChanged = { state ->
                onWebRtcStateChanged?.invoke(state)
            }
        )

        createPeerConnection(roomId, "phoneB")

        listenForIceCandidates(
            roomId = roomId,
            remoteUid = hostUid
        )

        listenForOffer(roomId)

        Log.d("DivideWebRTC", "Guest started for room: $roomId")
    }
}

data class IceCandidateMessage(
    val sdpMid: String?,
    val sdpMLineIndex: Int,
    val sdp: String
)
