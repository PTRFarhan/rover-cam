package com.steminist.rovercam.viewer

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.steminist.rovercam.R
import com.steminist.rovercam.common.Fb
import com.steminist.rovercam.common.NetMonitor
import com.steminist.rovercam.common.Prefs
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Viewer Android dengan auto switching.
 * Urutan prioritas mode AUTO: LOKAL (latensi terendah) -> ONLINE (WebRTC, bisa lewat 4G) -> BLUETOOTH.
 * Jika gambar berhenti beberapa detik, pindah ke jalur berikutnya. Saat di jalur cadangan,
 * jalur yang lebih baik dicek berkala dan dipakai lagi begitu tersedia.
 */
class ViewerActivity : AppCompatActivity(), ViewCallback {
    enum class Mode(val label: String) { LOCAL("Lokal"), ONLINE("Online"), BT("Bluetooth") }

    private lateinit var prefs: Prefs
    private lateinit var renderer: SurfaceViewRenderer
    private lateinit var image: ImageView
    private lateinit var tvStatus: TextView
    private lateinit var overlay: View
    private lateinit var egl: EglBase
    private lateinit var net: NetMonitor
    private val main = Handler(Looper.getMainLooper())
    private val selections = listOf("AUTO", "LOCAL", "ONLINE", "BT")

    private var selection = "AUTO"
    private var active: ViewTransport? = null
    private var activeMode: Mode? = null
    private var activeSince = 0L
    @Volatile private var lastFrame = 0L
    @Volatile private var gotFirst = false
    private val frameCount = AtomicInteger()
    private var fps = 0f
    private var fpsT = 0L
    private val cooldown = HashMap<Mode, Long>()
    private var lastLocalProbe = 0L
    private var lastOnlineTry = 0L
    private var lastError = ""
    private var running = false

    private var discovery: LocalDiscovery? = null
    @Volatile private var nsdHost: String? = null
    @Volatile private var nsdPort = 8080
    private var watcher: RoverStatusWatcher? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_viewer)
        prefs = Prefs(this)
        renderer = findViewById(R.id.renderer)
        image = findViewById(R.id.image)
        tvStatus = findViewById(R.id.tvStatus)
        overlay = findViewById(R.id.overlay)
        egl = EglBase.create()
        renderer.init(egl.eglBaseContext, null)
        renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        renderer.setEnableHardwareScaler(true)
        net = NetMonitor(this) {}

        selection = prefs.viewerMode.takeIf { it in selections } ?: "AUTO"
        val sp = findViewById<Spinner>(R.id.spMode)
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Auto", "Lokal (WiFi/hotspot)", "Online (internet/4G)", "Bluetooth"))
        sp.setSelection(selections.indexOf(selection))
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val s = selections[pos]
                if (s == selection) return
                selection = s; prefs.viewerMode = s
                cooldown.clear(); lastError = ""
                stopActive()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        findViewById<Button>(R.id.btnBt).setOnClickListener { pickBtDevice() }
        findViewById<View>(R.id.root).setOnClickListener {
            overlay.visibility = if (overlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
    }

    override fun onStart() {
        super.onStart()
        running = true
        net.start()
        discovery = LocalDiscovery(this, prefs.roverId) { h, p -> nsdHost = h; nsdPort = p }.also { it.start() }
        if (Fb.isConfigured(prefs)) watcher = RoverStatusWatcher(this, prefs).also { it.start() }
        main.post(tick)
    }

    override fun onStop() {
        super.onStop()
        running = false
        main.removeCallbacks(tick)
        stopActive()
        discovery?.stop(); discovery = null
        watcher?.stop(); watcher = null
        net.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        renderer.release()
        egl.release()
    }

    // ---------- callback dari transport (thread apa saja) ----------

    override fun onJpeg(t: ViewTransport, bmp: Bitmap) {
        main.post {
            if (active !== t) return@post
            image.setImageBitmap(bmp)
            markFrame()
        }
    }

    override fun onRtcFrame(t: ViewTransport) { if (active === t) markFrame() }

    override fun onFailed(t: ViewTransport, reason: String) {
        main.post { if (active === t) failActive(reason) }
    }

    private fun markFrame() {
        lastFrame = SystemClock.elapsedRealtime()
        gotFirst = true
        frameCount.incrementAndGet()
    }

    // ---------- logika switching ----------

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            step()
            updateStatus()
            main.postDelayed(this, 1000)
        }
    }

    private fun firstTimeout(m: Mode) = when (m) { Mode.LOCAL -> 6000L; Mode.ONLINE -> 20_000L; Mode.BT -> 12_000L }

    private fun step() {
        val now = SystemClock.elapsedRealtime()
        val a = active
        if (a == null) {
            val order = if (selection == "AUTO") listOf(Mode.LOCAL, Mode.ONLINE, Mode.BT) else listOf(Mode.valueOf(selection))
            for (m in order) {
                if ((cooldown[m] ?: 0L) > now) continue
                if (startMode(m)) break
            }
            return
        }
        val m = activeMode ?: return
        val limit = if (!gotFirst) firstTimeout(m) else 6000L
        val ref = if (!gotFirst) activeSince else lastFrame
        if (now - ref > limit) {
            failActive(if (!gotFirst) "tidak ada gambar (timeout)" else "stream terhenti")
            return
        }
        if (selection != "AUTO" || !gotFirst) return
        // Naik kembali ke jalur yang lebih baik
        if (m != Mode.LOCAL && now - lastLocalProbe > 10_000 && (cooldown[Mode.LOCAL] ?: 0L) <= now) {
            lastLocalProbe = now
            localTarget()?.let { (h, p) ->
                probeLocal(h, p) { ok -> if (ok && active === a) { stopActive(); startMode(Mode.LOCAL) } }
            }
        }
        if (m == Mode.BT && now - lastOnlineTry > 60_000 && watcher?.fresh() == true && net.hasInternet()) {
            lastOnlineTry = now
            stopActive(); startMode(Mode.ONLINE)
        }
    }

    private fun startMode(m: Mode): Boolean {
        val t: ViewTransport = when (m) {
            Mode.LOCAL -> localTarget()?.let { (h, p) -> MjpegTransport(h, p, this) }
            Mode.ONLINE -> if (Fb.isConfigured(prefs)) RtcTransport(this, prefs, egl, renderer, this) else null
            Mode.BT -> btDevice()?.let { BtTransport(it, this) }
        } ?: return false
        renderer.visibility = if (m == Mode.ONLINE) View.VISIBLE else View.GONE
        image.visibility = if (m == Mode.ONLINE) View.GONE else View.VISIBLE
        active = t; activeMode = m
        activeSince = SystemClock.elapsedRealtime()
        gotFirst = false
        t.start()
        return true
    }

    private fun failActive(reason: String) {
        val m = activeMode
        stopActive()
        if (m != null) {
            lastError = "${m.label}: $reason"
            cooldown[m] = SystemClock.elapsedRealtime() + if (selection == "AUTO") 8000L else 3000L
        }
    }

    private fun stopActive() {
        active?.stop()
        active = null; activeMode = null; gotFirst = false
        renderer.clearImage()
    }

    private fun localTarget(): Pair<String, Int>? {
        val manual = prefs.manualHost
        if (manual.isNotBlank()) {
            val h = manual.removePrefix("http://").substringBefore("/")
            return h.substringBefore(":") to (h.substringAfter(":", "").toIntOrNull() ?: 8080)
        }
        nsdHost?.let { return it to nsdPort }
        val w = watcher
        if (w != null && net.hasWifi()) w.ip?.let { return it to w.port }
        return null
    }

    private fun probeLocal(h: String, p: Int, cb: (Boolean) -> Unit) {
        thread(isDaemon = true) {
            val ok = try {
                val c = URL("http://$h:$p/status").openConnection() as HttpURLConnection
                c.connectTimeout = 1500; c.readTimeout = 1500
                val code = c.responseCode
                c.disconnect()
                code == 200
            } catch (_: Exception) { false }
            main.post { cb(ok) }
        }
    }

    // ---------- Bluetooth ----------

    private fun btPermOk() = Build.VERSION.SDK_INT < 31 ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun btDevice(): BluetoothDevice? {
        if (prefs.btDevice.isBlank() || !btPermOk()) return null
        val ad = (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return null
        if (!ad.isEnabled) return null
        return try { ad.getRemoteDevice(prefs.btDevice) } catch (_: Exception) { null }
    }

    @SuppressLint("MissingPermission")
    private fun pickBtDevice() {
        if (!btPermOk()) {
            if (Build.VERSION.SDK_INT >= 31) requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 2)
            return
        }
        val ad = (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (ad == null || !ad.isEnabled) { Toast.makeText(this, "Nyalakan Bluetooth dulu", Toast.LENGTH_LONG).show(); return }
        val devices = ad.bondedDevices.toList()
        if (devices.isEmpty()) {
            Toast.makeText(this, "Belum ada perangkat ter-pair. Pair HP kamera di Pengaturan Bluetooth.", Toast.LENGTH_LONG).show()
            return
        }
        val names = devices.map { "${it.name ?: "?"} (${it.address})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Pilih HP kamera")
            .setItems(names) { _, i ->
                prefs.btDevice = devices[i].address
                prefs.btName = devices[i].name ?: devices[i].address
                cooldown.remove(Mode.BT)
                if (activeMode == Mode.BT) stopActive()
            }.show()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == 2 && btPermOk()) pickBtDevice()
    }

    // ---------- status ----------

    private fun updateStatus() {
        val now = SystemClock.elapsedRealtime()
        if (now - fpsT >= 2000) { fps = frameCount.getAndSet(0) * 1000f / (now - fpsT).coerceAtLeast(1); fpsT = now }
        val a = active
        val sb = StringBuilder()
        sb.append("Rover ${prefs.roverId} | pilihan ${selection} -> ")
        sb.append(if (a == null) "mencari jalur..." else "${a.label} ${if (gotFirst) "%.1f fps".format(fps) else "menghubungkan..."}")
        sb.append('\n').append(watcher?.info ?: "Firebase belum diatur, mode online tidak tersedia")
        sb.append("\nViewer: ${net.summary()}")
        sb.append(" | lokal: ").append(localTarget()?.let { "${it.first}:${it.second}" } ?: "belum ketemu")
        sb.append(" | BT: ").append(prefs.btName.ifBlank { "belum dipilih" })
        if (lastError.isNotBlank()) sb.append("\nTerakhir gagal: ").append(lastError)
        tvStatus.text = sb.toString()
    }
}
