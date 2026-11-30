package com.steminist.rovercam.camera

import android.Manifest
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.steminist.rovercam.R
import com.steminist.rovercam.common.Fb
import com.steminist.rovercam.common.NetMonitor
import com.steminist.rovercam.common.Prefs
import com.steminist.rovercam.common.Rtc
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** HP yang dipasang di rover. Semua jalur (lokal, online, Bluetooth) bisa aktif bersamaan. */
class CameraActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs
    private val hub = FrameHub()
    private lateinit var analysisExec: ExecutorService
    private lateinit var net: NetMonitor
    private lateinit var nsd: NsdAdvertiser
    private var mjpeg: MjpegServer? = null
    private var bt: BtCamServer? = null
    private var rtc: WebRtcPublisher? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var previewOn = true
    private var dim = false
    private var started = false
    private val main = Handler(Looper.getMainLooper())

    private lateinit var previewView: PreviewView
    private lateinit var tvStatus: TextView
    private lateinit var swAuto: Switch
    private lateinit var cbLocal: CheckBox
    private lateinit var cbOnline: CheckBox
    private lateinit var cbBt: CheckBox
    private lateinit var spNet: Spinner
    private val netValues = listOf(Prefs.NET_AUTO, Prefs.NET_WIFI, Prefs.NET_CELL)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_camera)
        prefs = Prefs(this)
        analysisExec = Executors.newSingleThreadExecutor()
        hub.targetFps = prefs.fps
        hub.jpegQuality = prefs.jpegQuality
        hub.btFps = prefs.btFps
        hub.userRotation = prefs.rotation

        previewView = findViewById(R.id.preview)
        tvStatus = findViewById(R.id.tvStatus)
        swAuto = findViewById(R.id.swAuto)
        cbLocal = findViewById(R.id.cbLocal)
        cbOnline = findViewById(R.id.cbOnline)
        cbBt = findViewById(R.id.cbBt)
        spNet = findViewById(R.id.spNet)
        spNet.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Online: Auto", "Online: WiFi saja", "Online: 4G saja"))

        loadControls()
        val onChange = { _: Any -> if (started) { saveControls(); applyConfig() } }
        swAuto.setOnCheckedChangeListener { _, _ -> onChange(0) }
        cbLocal.setOnCheckedChangeListener { _, _ -> onChange(0) }
        cbOnline.setOnCheckedChangeListener { _, _ -> onChange(0) }
        cbBt.setOnCheckedChangeListener { _, _ -> onChange(0) }
        spNet.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) = onChange(0)
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        findViewById<Button>(R.id.btnPreview).setOnClickListener { b ->
            previewOn = !previewOn
            (b as Button).text = if (previewOn) "Preview: ON" else "Preview: OFF (hemat)"
            bindCamera()
        }
        findViewById<Button>(R.id.btnDim).setOnClickListener {
            dim = !dim
            val lp = window.attributes
            lp.screenBrightness = if (dim) 0.02f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = lp
        }

        net = NetMonitor(this) { main.post { onNetChanged() } }
        net.start()
        nsd = NsdAdvertiser(this)

        val need = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 31) need += Manifest.permission.BLUETOOTH_CONNECT
        val missing = need.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startAll() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startAll()
        else { Toast.makeText(this, "Izin kamera diperlukan", Toast.LENGTH_LONG).show(); finish() }
    }

    private fun startAll() {
        if (started) return
        started = true
        Rtc.init(this)
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({ cameraProvider = f.get(); bindCamera() }, ContextCompat.getMainExecutor(this))
        applyConfig()
        main.post(statusTick)
    }

    @Suppress("DEPRECATION")
    private fun bindCamera() {
        val provider = cameraProvider ?: return
        val (w, h) = prefs.resolutionSize()
        val rotation = windowManager.defaultDisplay.rotation
        val selector = ResolutionSelector.Builder()
            .setResolutionStrategy(ResolutionStrategy(Size(w, h), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
            .build()
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(selector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setTargetRotation(rotation)
            .build()
        analysis.setAnalyzer(analysisExec, hub)
        provider.unbindAll()
        try {
            if (previewOn) {
                val preview = Preview.Builder().setTargetRotation(rotation).build()
                preview.setSurfaceProvider(previewView.surfaceProvider)
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } else {
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Kamera gagal: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun loadControls() {
        swAuto.isChecked = prefs.camAuto
        cbLocal.isChecked = prefs.enLocal
        cbOnline.isChecked = prefs.enOnline
        cbBt.isChecked = prefs.enBt
        spNet.setSelection(netValues.indexOf(prefs.onlineNet).coerceAtLeast(0))
        updateControlEnable()
    }

    private fun saveControls() {
        prefs.camAuto = swAuto.isChecked
        prefs.enLocal = cbLocal.isChecked
        prefs.enOnline = cbOnline.isChecked
        prefs.enBt = cbBt.isChecked
        prefs.onlineNet = netValues[spNet.selectedItemPosition.coerceIn(0, 2)]
        updateControlEnable()
    }

    private fun updateControlEnable() {
        val manual = !swAuto.isChecked
        cbLocal.isEnabled = manual; cbOnline.isEnabled = manual; cbBt.isEnabled = manual; spNet.isEnabled = manual
    }

    private fun btPermOk() = Build.VERSION.SDK_INT < 31 ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** Nyalakan atau matikan tiap jalur sesuai mode Auto / Manual. */
    private fun applyConfig() {
        val auto = prefs.camAuto
        val wantLocal = auto || prefs.enLocal
        val wantOnline = auto || prefs.enOnline
        val wantBt = (auto || prefs.enBt) && btPermOk()
        val netMode = if (auto) Prefs.NET_AUTO else prefs.onlineNet

        if (wantLocal && mjpeg == null) {
            mjpeg = MjpegServer(this, prefs.httpPort, hub, ::configJs, ::statusJson).also { it.start() }
            nsd.register(prefs.roverId, prefs.httpPort)
        } else if (!wantLocal && mjpeg != null) {
            mjpeg?.stop(); mjpeg = null; nsd.unregister()
        }

        if (wantOnline) {
            if (rtc == null || rtc?.netMode != netMode) {
                rtc?.stop()
                rtc = WebRtcPublisher(this, prefs, hub, netMode, ::statusExtra).also { it.start() }
            }
        } else { rtc?.stop(); rtc = null }
        // Tahan 4G tetap hidup supaya bisa jadi cadangan saat WiFi putus / WiFi tanpa internet
        net.keepCellular(wantOnline && netMode != Prefs.NET_WIFI)

        if (wantBt && bt == null) {
            val s = BtCamServer(this, hub)
            if (s.start()) bt = s else btState = s.state
        } else if (!wantBt && bt != null) { bt?.stop(); bt = null }
    }

    private var btState = "mati"

    private fun onNetChanged() {
        if (mjpeg != null) nsd.register(prefs.roverId, prefs.httpPort)
        // BT yang tadinya mati mungkin sudah dinyalakan
        if (started && bt == null && (prefs.camAuto || prefs.enBt)) applyConfig()
    }

    private fun battery(): Int =
        (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

    private fun statusExtra(): Map<String, Any> {
        val ips = NetMonitor.localIps()
        return mapOf(
            "ip" to (ips.firstOrNull() ?: ""),
            "ips" to ips.joinToString(","),
            "port" to prefs.httpPort,
            "net" to net.summary(),
            "w" to hub.frameW, "h" to hub.frameH, "fps" to prefs.fps,
            "bat" to battery(),
            "local" to (mjpeg != null),
            "bt" to (bt != null)
        )
    }

    private fun statusJson(): String {
        val o = JSONObject()
        statusExtra().forEach { (k, v) -> o.put(k, v) }
        o.put("rover", prefs.roverId)
        o.put("viewersLocal", mjpeg?.viewers ?: 0)
        o.put("viewersOnline", rtc?.viewers ?: 0)
        o.put("viewersBt", bt?.viewers ?: 0)
        return o.toString()
    }

    /** config.js untuk web viewer yang dibuka langsung dari HP ini (http://IP:port). */
    private fun configJs(): String {
        val ice = JSONArray().put(JSONObject().put("urls",
            JSONArray().put("stun:stun.l.google.com:19302").put("stun:stun1.l.google.com:19302")))
        val turn = prefs.turnUrlEff().split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (turn.isNotEmpty()) {
            val arr = JSONArray(); turn.forEach { arr.put(it) }
            ice.put(JSONObject().put("urls", arr).put("username", prefs.turnUserEff()).put("credential", prefs.turnPassEff()))
        }
        val o = JSONObject()
            .put("roverId", prefs.roverId)
            .put("firebaseText", Fb.configText(prefs))
            .put("iceServers", ice)
            .put("local", JSONObject().put("sameOrigin", true))
        return "window.ROVER_CONFIG = $o;\n"
    }

    private val statusTick = object : Runnable {
        override fun run() {
            updateStatus()
            main.postDelayed(this, 1000)
        }
    }

    private fun updateStatus() {
        val ips = NetMonitor.localIps()
        val ipText = if (ips.isEmpty()) "-" else ips.joinToString(", ") { "http://$it:${prefs.httpPort}" }
        val sb = StringBuilder()
        sb.append("Rover ID : ${prefs.roverId}   Mode: ${if (prefs.camAuto) "AUTO" else "MANUAL"}\n")
        sb.append("Kamera   : ${hub.frameW}x${hub.frameH}  ${"%.0f".format(hub.cameraFps)} fps sensor, target ${prefs.fps}\n")
        sb.append("Jaringan : ${net.summary()}   Baterai ${battery()}%\n")
        sb.append("Lokal    : ").append(mjpeg?.let { m -> (m.lastError?.let { "error $it" } ?: ipText) + "  (${m.viewers} penonton)" } ?: "mati").append('\n')
        sb.append("Online   : ").append(rtc?.let { "${it.state} [${it.netMode}]" } ?: "mati").append('\n')
        sb.append("Bluetooth: ").append(bt?.let { "${it.state} (${it.viewers} penonton)" } ?: btState)
        tvStatus.text = sb.toString()
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        rtc?.stop(); rtc = null
        mjpeg?.stop(); mjpeg = null
        bt?.stop(); bt = null
        nsd.unregister()
        net.stop()
        cameraProvider?.unbindAll()
        analysisExec.shutdown()
    }
}
