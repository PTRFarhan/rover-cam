package com.steminist.rovercam.viewer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import com.google.firebase.FirebaseApp
import com.google.firebase.database.ChildEventListener
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.ServerValue
import com.google.firebase.database.ValueEventListener
import com.steminist.rovercam.common.ChildAdded
import com.steminist.rovercam.common.Fb
import com.steminist.rovercam.common.PcObserver
import com.steminist.rovercam.common.Prefs
import com.steminist.rovercam.common.Proto
import com.steminist.rovercam.common.Rtc
import com.steminist.rovercam.common.SdpAdapter
import com.steminist.rovercam.common.ValueL
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

interface ViewCallback {
    fun onJpeg(t: ViewTransport, bmp: Bitmap)
    fun onRtcFrame(t: ViewTransport)
    fun onFailed(t: ViewTransport, reason: String)
}

interface ViewTransport {
    val label: String
    fun start()
    fun stop()
}

/** LOKAL: baca MJPEG dari http://host:port/stream */
class MjpegTransport(private val host: String, private val port: Int, private val cb: ViewCallback) : ViewTransport {
    override val label = "Lokal $host:$port"
    @Volatile private var running = false
    @Volatile private var conn: HttpURLConnection? = null

    override fun start() {
        running = true
        thread(name = "mjpeg-client", isDaemon = true) {
            try {
                val c = URL("http://$host:$port/stream").openConnection() as HttpURLConnection
                conn = c
                c.connectTimeout = 3000
                c.readTimeout = 6000
                c.useCaches = false
                val input = BufferedInputStream(c.inputStream, 64 * 1024)
                while (running) {
                    var len = -1
                    while (true) {
                        val line = readLine(input) ?: throw IOException("stream ditutup")
                        if (line.isEmpty()) { if (len >= 0) break else continue }
                        if (line.startsWith("Content-Length", ignoreCase = true))
                            len = line.substringAfter(":").trim().toInt()
                    }
                    val buf = ByteArray(len)
                    var off = 0
                    while (off < len) {
                        val n = input.read(buf, off, len - off)
                        if (n < 0) throw IOException("stream ditutup")
                        off += n
                    }
                    BitmapFactory.decodeByteArray(buf, 0, len)?.let { cb.onJpeg(this, it) }
                }
            } catch (e: Exception) {
                if (running) cb.onFailed(this, e.message ?: "koneksi lokal putus")
            } finally { conn?.disconnect() }
        }
    }

    override fun stop() {
        running = false
        val c = conn
        thread(isDaemon = true) { try { c?.disconnect() } catch (_: Exception) {} }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return null
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 4096) throw IOException("header rusak")
        }
        return sb.toString()
    }
}

/** BLUETOOTH: RFCOMM ke HP kamera yang sudah di-pair. */
@SuppressLint("MissingPermission")
class BtTransport(private val device: BluetoothDevice, private val cb: ViewCallback) : ViewTransport {
    override val label: String = "Bluetooth " + btName(device)
    @Volatile private var running = false
    @Volatile private var sock: BluetoothSocket? = null

    override fun start() {
        running = true
        thread(name = "bt-client", isDaemon = true) {
            try {
                val s = device.createInsecureRfcommSocketToServiceRecord(Proto.BT_UUID)
                sock = s
                s.connect()
                val din = DataInputStream(BufferedInputStream(s.inputStream, 32 * 1024))
                while (running) {
                    if (din.readUnsignedByte() != 'R'.code) continue
                    if (din.readUnsignedByte() != 'C'.code) continue
                    val len = din.readInt()
                    if (len <= 0 || len > 3_000_000) continue
                    val buf = ByteArray(len)
                    din.readFully(buf)
                    BitmapFactory.decodeByteArray(buf, 0, len)?.let { cb.onJpeg(this, it) }
                }
            } catch (e: Exception) {
                if (running) cb.onFailed(this, e.message ?: "Bluetooth putus")
            } finally { try { sock?.close() } catch (_: IOException) {} }
        }
    }

    override fun stop() {
        running = false
        try { sock?.close() } catch (_: IOException) {}
    }
}

@SuppressLint("MissingPermission")
private fun btName(d: BluetoothDevice): String =
    try { d.name ?: d.address } catch (_: SecurityException) { d.address }

/** ONLINE: WebRTC, viewer membuat offer (recvonly), kamera membalas answer lewat Firebase. */
class RtcTransport(
    private val ctx: Context,
    private val prefs: Prefs,
    private val egl: EglBase,
    private val renderer: SurfaceViewRenderer,
    private val cb: ViewCallback
) : ViewTransport {
    override val label = "Online (WebRTC)"
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    @Volatile private var stopped = false
    private var factory: PeerConnectionFactory? = null
    @Volatile private var pc: PeerConnection? = null
    private var ref: DatabaseReference? = null
    private var offerWritten = false
    private var remoteSet = false
    private var answered = false
    private val localPending = mutableListOf<Map<String, Any>>()
    private val remotePending = mutableListOf<IceCandidate>()
    private var answerL: ValueEventListener? = null
    private var errL: ValueEventListener? = null
    private var ccL: ChildEventListener? = null

    private val sink = object : VideoSink {
        override fun onFrame(frame: VideoFrame) {
            renderer.onFrame(frame)
            cb.onRtcFrame(this@RtcTransport)
        }
    }

    override fun start() {
        Rtc.init(ctx)
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        val app = Fb.app(ctx, prefs)
        if (app == null) { fail("Firebase belum diatur"); return }
        Fb.ensureAuth(app) { ok, err ->
            main.post {
                if (stopped) return@post
                if (ok) begin(app) else fail("login Firebase gagal: $err")
            }
        }
    }

    private fun fail(reason: String) = main.post { if (!stopped) cb.onFailed(this, reason) }

    private fun begin(app: FirebaseApp) {
        val sessions = Fb.roverRef(app, prefs).child("sessions")
        val r = sessions.push(); ref = r
        val f = factory ?: return
        val p = f.createPeerConnection(Rtc.config(prefs), object : PcObserver() {
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null) return
                val m = Rtc.candToMap(candidate)
                synchronized(lock) {
                    if (stopped) return
                    if (offerWritten) r.child("vc").push().setValue(m) else localPending.add(m)
                }
            }
            override fun onTrack(transceiver: RtpTransceiver?) {
                (transceiver?.receiver?.track() as? VideoTrack)?.addSink(sink)
            }
            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                if (newState == PeerConnection.PeerConnectionState.FAILED)
                    fail("WebRTC gagal tersambung (di 4G biasanya perlu TURN)")
            }
        })
        if (p == null) { fail("gagal membuat PeerConnection"); return }
        pc = p
        p.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        )
        p.createOffer(SdpAdapter(onCreate = { offer ->
            p.setLocalDescription(SdpAdapter(onSet = { main.post { writeOffer(r, offer) } },
                onFail = { fail("setLocal: $it") }), offer)
        }, onFail = { fail("createOffer: $it") }), MediaConstraints())
    }

    private fun writeOffer(r: DatabaseReference, offer: SessionDescription) {
        if (stopped) return
        r.onDisconnect().removeValue()
        r.updateChildren(mapOf(
            "offer" to mapOf("type" to "offer", "sdp" to offer.description),
            "ts" to ServerValue.TIMESTAMP
        ))
        synchronized(lock) {
            offerWritten = true
            localPending.forEach { r.child("vc").push().setValue(it) }
            localPending.clear()
        }
        answerL = r.child("answer").addValueEventListener(ValueL ans@{ s ->
            val sdp = s.child("sdp").getValue(String::class.java) ?: return@ans
            if (answered) return@ans
            answered = true
            pc?.setRemoteDescription(SdpAdapter(onSet = {
                synchronized(lock) {
                    remoteSet = true
                    val p = pc
                    if (p != null && !stopped) remotePending.forEach { p.addIceCandidate(it) }
                    remotePending.clear()
                }
            }, onFail = { fail("setRemote: $it") }), SessionDescription(SessionDescription.Type.ANSWER, sdp))
        })
        ccL = r.child("cc").addChildEventListener(ChildAdded cc@{ s ->
            val c = Rtc.snapToCand(s) ?: return@cc
            synchronized(lock) {
                val p = pc
                if (!stopped) {
                    if (remoteSet && p != null) p.addIceCandidate(c) else remotePending.add(c)
                }
            }
        })
        errL = r.child("error").addValueEventListener(ValueL { s ->
            s.getValue(String::class.java)?.let { fail("rover: $it") }
        })
    }

    override fun stop() {
        synchronized(lock) { stopped = true }
        val r = ref
        if (r != null) {
            answerL?.let { r.child("answer").removeEventListener(it) }
            errL?.let { r.child("error").removeEventListener(it) }
            ccL?.let { r.child("cc").removeEventListener(it) }
            r.onDisconnect().cancel()
            r.removeValue()
        }
        val p = pc; pc = null
        try { p?.dispose() } catch (_: Exception) {}
        try { factory?.dispose() } catch (_: Exception) {}
        factory = null
    }
}
