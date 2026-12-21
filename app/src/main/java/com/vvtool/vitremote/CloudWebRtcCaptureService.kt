package com.vvtool.vitremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.google.firebase.FirebaseApp
import com.google.firebase.database.*
import org.webrtc.*
import java.util.UUID

/** Exclusive AppPilot cloud capture. Uses ScreenCapturerAndroid; never shares the legacy encoder VirtualDisplay. */
class CloudWebRtcCaptureService : Service() {
    companion object {
        @Volatile var instance: CloudWebRtcCaptureService? = null
            private set
        fun start(ctx: Context, code: Int, data: Intent) {
            val i = Intent(ctx, CloudWebRtcCaptureService::class.java).putExtra("code", code).putExtra("data", data)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, CloudWebRtcCaptureService::class.java))
    }
    private val deviceId: String by lazy {
        val aid = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "android-id-unavailable"
        UUID.nameUUIDFromBytes((aid + "|" + packageName).toByteArray(Charsets.UTF_8)).toString()
    }
    private val signal by lazy { FirebaseDatabase.getInstance("https://waw24444-80291-default-rtdb.firebaseio.com/").reference.child("apppilot/webrtc").child(deviceId) }
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var source: VideoSource? = null
    private var helper: SurfaceTextureHelper? = null
    private var answerListener: ValueEventListener? = null
    private var remoteIceListener: ChildEventListener? = null
    private var iceConfigListener: ValueEventListener? = null
    private val pendingRemoteIce = mutableListOf<IceCandidate>()
    private val sessionId = UUID.randomUUID().toString()
    @Volatile private var currentOfferId = ""
    @Volatile private var currentLocalUfrag = ""
    @Volatile private var currentRemoteUfrag = ""
    @Volatile private var appliedAnswerOfferId = ""
    @Volatile private var applyingAnswerOfferId = ""
    private var lastRestartRequestId = ""
    private var restartListener: ValueEventListener? = null
    private var firebaseConnectionListener: ValueEventListener? = null
    private val recoveryHandler = Handler(Looper.getMainLooper())
    @Volatile private var signalingConnected = false
    @Volatile private var recoveryScheduled = false
    private var recoveryAttempts = 0
    private val recoveryRunnable = Runnable {
        recoveryScheduled = false
        val state = peer?.iceConnectionState()
        if (signalingConnected && state in setOf(PeerConnection.IceConnectionState.FAILED, PeerConnection.IceConnectionState.DISCONNECTED) && recoveryAttempts < 5) {
            recoveryAttempts++
            try {
                peer?.restartIce()
                publishOffer(true)
                report("status", "Automatic ICE recovery attempt $recoveryAttempts/5; waiting for Admin renegotiation")
            } catch (e: Exception) {
                report("error", "Automatic ICE recovery failed: ${e.message}")
            }
            scheduleRecovery(12_000L * recoveryAttempts)
        }
    }
    private val egl = EglBase.create()

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() { super.onCreate(); instance = this; foreground(); FirebaseApp.initializeApp(this) }
    private fun foreground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("cloud_cap", "AppPilot cloud video", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 71, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "cloud_cap") else @Suppress("DEPRECATION") Notification.Builder(this))
            .setSmallIcon(R.drawable.ic_cast).setContentTitle("AppPilot cloud video").setContentText("Screen sharing is active").setOngoing(true).setContentIntent(pi).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(71, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) else startForeground(71, n)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        @Suppress("DEPRECATION") val data = intent?.getParcelableExtra<Intent>("data")
        val code = intent?.getIntExtra("code", 0) ?: 0
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        // Ensure the original capture pipeline is not holding its own projection/display.
        CaptureService.stop(this)
        try { begin(code, data) } catch (e: Exception) { report("error", "Cloud capture startup failed: ${e.message}"); stopSelf() }
        return START_NOT_STICKY
    }
    private fun begin(code: Int, data: Intent) {
        val init = PeerConnectionFactory.InitializationOptions.builder(this).createInitializationOptions()
        PeerConnectionFactory.initialize(init)
        factory = PeerConnectionFactory.builder().setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)).setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext)).createPeerConnectionFactory()
        val projection = ScreenCapturerAndroid(data, object : MediaProjection.Callback() { override fun onStop() { stopSelf() } })
        capturer = projection
        source = factory!!.createVideoSource(true)
        helper = SurfaceTextureHelper.create("AppPilotScreenCapture", egl.eglBaseContext)
        projection.initialize(helper, this, source!!.capturerObserver)
        val size = DeviceInfo.screenSize(this)
        projection.startCapture(size.x.coerceAtLeast(320), size.y.coerceAtLeast(320), 15)
        signal.child("sessionId").setValue(sessionId)
        val config = PeerConnection.RTCConfiguration(listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()))
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        peer = factory!!.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {
                report("ice", s.name)
                if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) {
                    recoveryAttempts = 0
                    recoveryHandler.removeCallbacks(recoveryRunnable)
                    recoveryScheduled = false
                    report("status", "WebRTC media path connected")
                } else if (s == PeerConnection.IceConnectionState.FAILED || s == PeerConnection.IceConnectionState.DISCONNECTED) {
                    report("status", "WebRTC path interrupted; attempting automatic ICE recovery")
                    scheduleRecovery(5_000L)
                }
            }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) { report("iceGathering", s.name) }
            override fun onIceCandidate(c: IceCandidate) {
                val offerId = currentOfferId
                if (offerId.isBlank()) return
                // During an ICE restart, libwebrtc can finish delivering candidates from the
                // previous gathering cycle. Never label those with the new offer ID.
                val candidateUfrag = Regex("\\bufrag\\s+([^\\s]+)").find(c.sdp)?.groupValues?.get(1)
                val activeUfrag = currentLocalUfrag
                // If libwebrtc does not identify the generation, drop the candidate rather
                // than risk attaching an old-gathering candidate to a fresh ICE-restart offer.
                if (activeUfrag.isBlank() || candidateUfrag != activeUfrag) return
                signal.child("phoneCandidates").push().setValue(mapOf("sessionId" to sessionId, "offerId" to offerId, "usernameFragment" to candidateUfrag, "sdpMid" to c.sdpMid, "sdpMLineIndex" to c.sdpMLineIndex, "candidate" to c.sdp))
            }
            override fun onIceCandidatesRemoved(c: Array<IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(c: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver, streams: Array<MediaStream>) {}
            override fun onTrack(t: RtpTransceiver) {}
        }) ?: error("Could not create WebRTC peer connection")
        iceConfigListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val configured = mutableListOf<PeerConnection.IceServer>()
                for (entry in snapshot.children) {
                    val urlNode = entry.child("urls")
                    val urls: List<String> = urlNode.getValue(String::class.java)?.trim()?.takeIf { it.isNotBlank() }?.let { listOf(it) }
                        ?: urlNode.children.mapNotNull { it.getValue(String::class.java)?.trim()?.takeIf(String::isNotBlank) }.takeIf { it.isNotEmpty() }
                        ?: continue
                    val username = entry.child("username").getValue(String::class.java).orEmpty()
                    val credential = entry.child("credential").getValue(String::class.java).orEmpty()
                    val builder = PeerConnection.IceServer.builder(urls)
                    if (username.isNotBlank()) builder.setUsername(username)
                    if (credential.isNotBlank()) builder.setPassword(credential)
                    configured.add(builder.createIceServer())
                }
                val servers = (listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()) + configured).distinctBy { it.urls }
                val updated = PeerConnection.RTCConfiguration(servers).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
                if (peer?.setConfiguration(updated) == true && peer?.iceConnectionState() in setOf(PeerConnection.IceConnectionState.FAILED, PeerConnection.IceConnectionState.DISCONNECTED)) {
                    peer?.restartIce()
                    publishOffer(true)
                    report("status", "ICE configuration updated; ICE restart offer published")
                }
            }
            override fun onCancelled(error: DatabaseError) { report("error", "TURN configuration read failed: ${error.message}") }
        }
        FirebaseDatabase.getInstance("https://waw24444-80291-default-rtdb.firebaseio.com/").reference.child("apppilot/config/webrtcIceServers").addValueEventListener(iceConfigListener!!)
        firebaseConnectionListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                signalingConnected = snapshot.getValue(Boolean::class.java) == true
                if (signalingConnected) report("signaling", "CONNECTED")
                if (signalingConnected && peer?.iceConnectionState() !in setOf(PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED)) {
                    recoveryAttempts = 0
                    scheduleRecovery(3_000L)
                }
            }
            override fun onCancelled(error: DatabaseError) { signalingConnected = false; report("error", "Firebase signaling state unavailable: ${error.message}") }
        }
        FirebaseDatabase.getInstance("https://waw24444-80291-default-rtdb.firebaseio.com/").reference.child(".info/connected").addValueEventListener(firebaseConnectionListener!!)
        val track = factory!!.createVideoTrack("apppilot-screen", source)
        peer!!.addTrack(track, listOf("apppilot-screen"))
        signal.child("offer").removeValue(); signal.child("phoneCandidates").removeValue(); signal.child("adminCandidates").removeValue(); signal.child("answer").removeValue()
        publishOffer(false)
        restartListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val requestedSession = snapshot.child("sessionId").getValue(String::class.java)
                val requestId = snapshot.child("requestId").getValue(String::class.java).orEmpty()
                if (requestedSession != sessionId || requestId.isBlank() || requestId == lastRestartRequestId) return
                lastRestartRequestId = requestId
                peer?.restartIce()
                publishOffer(true)
            }
            override fun onCancelled(error: DatabaseError) { report("error", "ICE restart request listener failed: ${error.message}") }
        }
        signal.child("restartRequest").addValueEventListener(restartListener!!)
        answerListener = object : ValueEventListener {
            override fun onDataChange(s: DataSnapshot) {
                val answerOfferId = s.child("offerId").getValue(String::class.java).orEmpty()
                if (s.child("sessionId").getValue(String::class.java) != sessionId || answerOfferId.isBlank() || answerOfferId != currentOfferId || answerOfferId == appliedAnswerOfferId || answerOfferId == applyingAnswerOfferId) return
                val sdp = s.child("sdp").getValue(String::class.java) ?: return
                val type = s.child("type").getValue(String::class.java) ?: "answer"
                val answer = SessionDescription(SessionDescription.Type.fromCanonicalForm(type), sdp)
                applyingAnswerOfferId = answerOfferId
                peer?.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        if (answerOfferId != currentOfferId) return
                        currentRemoteUfrag = Regex("a=ice-ufrag:([^\\r\\n]+)").find(sdp)?.groupValues?.get(1).orEmpty()
                        appliedAnswerOfferId = answerOfferId
                        pendingRemoteIce.toList().forEach { candidate ->
                            val candidateUfrag = Regex("\\bufrag\\s+([^\\s]+)").find(candidate.sdp)?.groupValues?.get(1)
                            if (currentRemoteUfrag.isNotBlank() && candidateUfrag == currentRemoteUfrag) peer?.addIceCandidate(candidate)
                        }
                        pendingRemoteIce.clear()
                        report("status", "Admin answer applied for current offer; ICE negotiation continuing")
                    }
                    override fun onSetFailure(e: String) { if (applyingAnswerOfferId == answerOfferId) applyingAnswerOfferId = ""; report("error", "Remote SDP failed: $e") }
                    override fun onCreateSuccess(d: SessionDescription) {}
                    override fun onCreateFailure(e: String) {}
                }, answer)
            }
            override fun onCancelled(e: DatabaseError) { report("error", e.message) }
        }
        signal.child("answer").addValueEventListener(answerListener!!)
        remoteIceListener = object : ChildEventListener {
            override fun onChildAdded(s: DataSnapshot, p: String?) {
                if (s.child("sessionId").getValue(String::class.java) != sessionId || s.child("offerId").getValue(String::class.java) != currentOfferId) return
                val c = s.child("candidate").getValue(String::class.java) ?: return
                val candidateUfrag = Regex("\\bufrag\\s+([^\\s]+)").find(c)?.groupValues?.get(1)
                if (currentRemoteUfrag.isNotBlank() && candidateUfrag != currentRemoteUfrag) return
                val mid = s.child("sdpMid").getValue(String::class.java); val line = s.child("sdpMLineIndex").getValue(Int::class.java) ?: 0
                val candidate = IceCandidate(mid, line, c)
                if (peer?.remoteDescription != null) peer?.addIceCandidate(candidate) else pendingRemoteIce.add(candidate)
            }
            override fun onChildChanged(s: DataSnapshot,p:String?){}; override fun onChildRemoved(s:DataSnapshot){}; override fun onChildMoved(s:DataSnapshot,p:String?){}; override fun onCancelled(e:DatabaseError){report("error",e.message)}
        }
        signal.child("adminCandidates").addChildEventListener(remoteIceListener!!)
        report("status", "ScreenCapturerAndroid active; waiting for browser answer")
    }
    private fun scheduleRecovery(delayMs: Long) {
        if (!signalingConnected || recoveryScheduled || recoveryAttempts >= 5) return
        recoveryScheduled = true
        recoveryHandler.removeCallbacks(recoveryRunnable)
        recoveryHandler.postDelayed(recoveryRunnable, delayMs)
    }

    private fun publishOffer(iceRestart: Boolean) {
        val connection = peer ?: return
        val offerId = UUID.randomUUID().toString()
        currentOfferId = offerId
        currentLocalUfrag = ""
        currentRemoteUfrag = ""
        appliedAnswerOfferId = ""
        applyingAnswerOfferId = ""
        pendingRemoteIce.clear()
        signal.child("phoneCandidates").removeValue()
        signal.child("adminCandidates").removeValue()
        signal.child("answer").removeValue()
        val constraints = MediaConstraints().apply {
            if (iceRestart) mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        }
        connection.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) {
                connection.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        if (offerId != currentOfferId) return
                        currentLocalUfrag = Regex("a=ice-ufrag:([^\\r\\n]+)").find(desc.description)?.groupValues?.get(1).orEmpty()
                        signal.child("offer").setValue(mapOf("sessionId" to sessionId, "offerId" to offerId, "type" to desc.type.canonicalForm(), "sdp" to desc.description))
                        report("status", if (iceRestart) "ICE restart offer sent" else "Offer sent; waiting for Admin browser")
                    }
                    override fun onSetFailure(error: String) { report("error", "Local SDP failed: $error") }
                    override fun onCreateSuccess(d: SessionDescription) {}
                    override fun onCreateFailure(error: String) {}
                }, desc)
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String) { report("error", "Offer creation failed: $error") }
            override fun onSetFailure(error: String) { report("error", "Offer setup failed: $error") }
        }, constraints)
    }

    private fun report(k: String, v: String) { signal.child(k).setValue(v); signal.child("updatedAt").setValue(ServerValue.TIMESTAMP) }
    override fun onDestroy() {
        answerListener?.let { signal.child("answer").removeEventListener(it) }; remoteIceListener?.let { signal.child("adminCandidates").removeEventListener(it) }
        restartListener?.let { signal.child("restartRequest").removeEventListener(it) }
        iceConfigListener?.let { FirebaseDatabase.getInstance("https://waw24444-80291-default-rtdb.firebaseio.com/").reference.child("apppilot/config/webrtcIceServers").removeEventListener(it) }
        firebaseConnectionListener?.let { FirebaseDatabase.getInstance("https://waw24444-80291-default-rtdb.firebaseio.com/").reference.child(".info/connected").removeEventListener(it) }
        recoveryHandler.removeCallbacksAndMessages(null)
        try { capturer?.stopCapture() } catch (_: Exception) {}; try { capturer?.dispose() } catch (_: Exception) {}
        try { peer?.close(); peer?.dispose() } catch (_: Exception) {}; try { source?.dispose(); helper?.dispose(); factory?.dispose(); egl.release() } catch (_: Exception) {}
        instance = null
        signal.child("status").setValue("stopped"); signal.child("sessionId").setValue(null); signal.child("offer").removeValue(); stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy()
    }
}
