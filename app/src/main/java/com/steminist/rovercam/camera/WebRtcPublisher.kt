package com.steminist.rovercam.camera

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.database.ChildEventListener
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.ServerValue
import com.steminist.rovercam.common.ChildAdded
import com.steminist.rovercam.common.Fb
import com.steminist.rovercam.common.PcObserver
import com.steminist.rovercam.common.Prefs
import com.steminist.rovercam.common.Proto
import com.steminist.rovercam.common.Rtc
import com.steminist.rovercam.common.SdpAdapter
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SessionDescription
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Mode ONLINE: WebRTC peer to peer, signaling lewat Firebase Realtime Database.
 * Struktur database:
 *   rovers/{id}/status            -> online, ts, ip, net, baterai (heartbeat 5 detik)
 *   rovers/{id}/sessions/{sid}    -> offer (dari viewer), answer (dari kamera), vc / cc (ICE candidates)
 *
 * netMode mengatur jalur: AUTO (WiFi dan 4G, ICE pilih terbaik), WIFI saja, atau CELL (4G saja).
 */
class WebRtcPublisher(
    private val ctx: Context,
    private val prefs: Prefs,
    private val hub: FrameHub,
    val netMode: String,
    private val statusExtra: () -> Map<String, Any>
) {
    @Volatile var state = "mati"; private set
    val viewers: Int get() = peers.size

    private val main = Handler(Looper.getMainLooper())
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var statusRef: DatabaseReference? = null
    private var sessionsRef: DatabaseReference? = null
    private var sessionsListener: ChildEventListener? = null
    private val peers = ConcurrentHashMap<String, Peer>()
    @Volatile private var stopped = false

    private class Peer(val sid: String, val pc: PeerConnection, val ref: DatabaseReference) {
        var remoteSet = false
        var closed = false
        val pending = mutableListOf<IceCandidate>()
        var vcListener: ChildEventListener? = null
        var disconnectedAt = 0L
    }

    fun start() {
        Rtc.init(ctx)
        val e = EglBase.create(); egl = e
        val opts = PeerConnectionFactory.Options().apply {
            // bit adapter WebRTC: 1=ethernet, 2=wifi, 4=cellular
            networkIgnoreMask = when (netMode) {
                Prefs.NET_WIFI -> 4
                Prefs.NET_CELL -> 1 or 2
                else -> 0
            }
        }
        val f = PeerConnectionFactory.builder()
            .setOptions(opts)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(e.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(e.eglBaseContext))
            .createPeerConnectionFactory()
        factory = f
        val src = f.createVideoSource(false); source = src
        track = f.createVideoTrack("rover-video", src)
        src.capturerObserver.onCapturerStarted(true)
        hub.setRtc(src.capturerObserver)

        val app = Fb.app(ctx, prefs)
        if (app == null) { state = "Firebase belum diatur"; return }
        login(app)
    }

    private fun login(app: FirebaseApp) {
        state = "login Firebase..."
        Fb.ensureAuth(app) { ok, err ->
            main.post {
                if (stopped) return@post
                if (ok) connectSignaling(app)
                else { state = "login gagal: $err"; main.postDelayed({ if (!stopped) login(app) }, 10_000) }
            }
        }
    }

    private val heartbeat = object : Runnable {
        override fun run() {
            if (stopped) return
            pushStatus()
            checkDisconnected()
            main.postDelayed(this, 5000)
        }
    }

    private fun connectSignaling(app: FirebaseApp) {
        val root = Fb.roverRef(app, prefs)
        val st = root.child("status"); statusRef = st
        st.onDisconnect().updateChildren(mapOf<String, Any>("online" to false))
        main.post(heartbeat)

        val sref = root.child("sessions"); sessionsRef = sref
        sessionsListener = sref.addChildEventListener(object : ChildEventListener {
            override fun onChildAdded(snapshot: DataSnapshot, previousChildName: String?) = handleSession(snapshot)
            override fun onChildChanged(snapshot: DataSnapshot, previousChildName: String?) = handleSession(snapshot)
            override fun onChildRemoved(snapshot: DataSnapshot) { snapshot.key?.let { closePeer(it, false) } }
            override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onCancelled(error: DatabaseError) { state = "signaling ditolak: ${error.message}" }
        })
        state = "online, menunggu penonton"
    }

    private fun pushStatus() {
        val ref = statusRef ?: return
        val m = HashMap<String, Any>(statusExtra())
        m["online"] = true
        m["ts"] = ServerValue.TIMESTAMP
        m["viewersOnline"] = peers.size
        ref.updateChildren(m)
    }

    private fun handleSession(s: DataSnapshot) {
        val sid = s.key ?: return
        if (stopped || peers.containsKey(sid)) return
        val sdp = s.child("offer").child("sdp").getValue(String::class.java) ?: return
        if (s.hasChild("answer") || s.hasChild("error")) return
        val ts = s.child("ts").getValue(Long::class.java) ?: 0L
        if (ts > 0 && abs(System.currentTimeMillis() - ts) > 5 * 60_000) { s.ref.removeValue(); return }
        val f = factory ?: return
        val tr = track ?: return
        if (peers.size >= Proto.MAX_ONLINE_VIEWERS) { s.ref.child("error").setValue("penonton penuh"); return }

        val ref = s.ref
        val pc = f.createPeerConnection(Rtc.config(prefs), object : PcObserver() {
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate != null) ref.child("cc").push().setValue(Rtc.candToMap(candidate))
            }
            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                main.post { onPeerState(sid, newState) }
            }
        }) ?: return
        val peer = Peer(sid, pc, ref)
        peers[sid] = peer
        state = "streaming ke ${peers.size} penonton"

        peer.vcListener = ref.child("vc").addChildEventListener(ChildAdded { c ->
            Rtc.snapToCand(c)?.let { addCand(peer, it) }
        })

        pc.setRemoteDescription(SdpAdapter(onSet = remote@{
            synchronized(peer) {
                if (peer.closed) return@remote
                peer.remoteSet = true
                peer.pending.forEach { peer.pc.addIceCandidate(it) }
                peer.pending.clear()
            }
            pc.addTrack(tr, listOf("rover"))
            pc.createAnswer(SdpAdapter(onCreate = { ans ->
                pc.setLocalDescription(SdpAdapter(onSet = {
                    ref.child("answer").setValue(mapOf("type" to "answer", "sdp" to ans.description))
                    applyBitrate(pc)
                }, onFail = { err -> Log.w(TAG, "setLocal: $err"); main.post { closePeer(sid, true) } }), ans)
            }, onFail = { err -> Log.w(TAG, "answer: $err"); main.post { closePeer(sid, true) } }), MediaConstraints())
        }, onFail = { err -> Log.w(TAG, "setRemote: $err"); main.post { closePeer(sid, true) } }),
            SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    private fun addCand(p: Peer, c: IceCandidate) {
        synchronized(p) {
            if (p.closed) return
            if (p.remoteSet) p.pc.addIceCandidate(c) else p.pending.add(c)
        }
    }

    private fun applyBitrate(pc: PeerConnection) {
        try {
            for (sender in pc.senders) {
                val params = sender.parameters
                for (enc in params.encodings) {
                    enc.maxBitrateBps = prefs.bitrateKbps * 1000
                    enc.maxFramerate = prefs.fps
                }
                sender.setParameters(params)
            }
        } catch (e: Exception) { Log.w(TAG, "bitrate", e) }
    }

    private fun onPeerState(sid: String, st: PeerConnection.PeerConnectionState?) {
        val p = peers[sid] ?: return
        when (st) {
            PeerConnection.PeerConnectionState.CONNECTED -> p.disconnectedAt = 0
            PeerConnection.PeerConnectionState.DISCONNECTED -> p.disconnectedAt = SystemClock.elapsedRealtime()
            PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.CLOSED -> closePeer(sid, true)
            else -> {}
        }
    }

    /** Penonton yang terputus lebih dari 10 detik dibuang. Viewer akan membuat sesi baru sendiri. */
    private fun checkDisconnected() {
        val now = SystemClock.elapsedRealtime()
        peers.values.filter { it.disconnectedAt > 0 && now - it.disconnectedAt > 10_000 }
            .forEach { closePeer(it.sid, true) }
    }

    private fun closePeer(sid: String, removeNode: Boolean) {
        val p = peers.remove(sid) ?: return
        synchronized(p) { p.closed = true }
        p.vcListener?.let { p.ref.child("vc").removeEventListener(it) }
        if (removeNode) p.ref.removeValue()
        try { p.pc.dispose() } catch (e: Exception) { Log.w(TAG, "dispose", e) }
        state = if (peers.isEmpty()) "online, menunggu penonton" else "streaming ke ${peers.size} penonton"
    }

    fun stop() {
        stopped = true
        main.removeCallbacks(heartbeat)
        sessionsListener?.let { sessionsRef?.removeEventListener(it) }
        peers.keys.toList().forEach { closePeer(it, true) }
        statusRef?.updateChildren(mapOf<String, Any>("online" to false))
        hub.setRtc(null)
        try {
            source?.capturerObserver?.onCapturerStopped()
            track?.dispose()
            source?.dispose()
            factory?.dispose()
            egl?.release()
        } catch (e: Exception) { Log.w(TAG, "stop", e) }
        track = null; source = null; factory = null; egl = null
        state = "mati"
    }

    companion object { private const val TAG = "WebRtcPublisher" }
}
