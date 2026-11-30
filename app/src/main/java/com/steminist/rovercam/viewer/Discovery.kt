package com.steminist.rovercam.viewer

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.SystemClock
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.ValueEventListener
import com.steminist.rovercam.common.Fb
import com.steminist.rovercam.common.Prefs
import com.steminist.rovercam.common.Proto
import com.steminist.rovercam.common.ValueL

/** Cari kamera di jaringan lokal lewat mDNS/NSD. */
class LocalDiscovery(ctx: Context, private val roverId: String, private val onFound: (String, Int) -> Unit) {
    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var lock: WifiManager.MulticastLock? = null
    private var active = false

    private val discL = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) {}
        override fun onDiscoveryStopped(type: String) {}
        override fun onStartDiscoveryFailed(type: String, code: Int) {}
        override fun onStopDiscoveryFailed(type: String, code: Int) {}
        override fun onServiceLost(info: NsdServiceInfo) {}
        override fun onServiceFound(info: NsdServiceInfo) {
            if (!info.serviceName.startsWith(Proto.NSD_PREFIX + roverId)) return
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, code: Int) {}
                override fun onServiceResolved(i: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val h = i.host?.hostAddress ?: return
                    onFound(h, i.port)
                }
            })
        }
    }

    fun start() {
        try {
            lock = wifi.createMulticastLock("rovercam").apply { setReferenceCounted(false); acquire() }
            nsd.discoverServices(Proto.NSD_TYPE, NsdManager.PROTOCOL_DNS_SD, discL)
            active = true
        } catch (_: Exception) {}
    }

    fun stop() {
        if (active) try { nsd.stopServiceDiscovery(discL) } catch (_: Exception) {}
        active = false
        try { lock?.release() } catch (_: Exception) {}
    }
}

/** Membaca status rover (online, IP lokal, baterai) dari Firebase. */
class RoverStatusWatcher(private val ctx: Context, private val prefs: Prefs) {
    @Volatile var online = false; private set
    @Volatile var ip: String? = null; private set
    @Volatile var port = 8080; private set
    @Volatile var info = "status rover belum diketahui"; private set
    @Volatile private var lastChange = 0L
    private var ref: DatabaseReference? = null
    private var listener: ValueEventListener? = null
    @Volatile private var stopped = false

    fun start() {
        val app = Fb.app(ctx, prefs) ?: run { info = "Firebase belum diatur (online tidak tersedia)"; return }
        Fb.ensureAuth(app) { ok, err ->
            if (stopped) return@ensureAuth
            if (!ok) { info = "login Firebase gagal: $err"; return@ensureAuth }
            val r = Fb.roverRef(app, prefs).child("status"); ref = r
            listener = r.addValueEventListener(ValueL { s ->
                online = s.child("online").getValue(Boolean::class.java) == true
                ip = s.child("ip").getValue(String::class.java)?.takeIf { it.isNotBlank() }
                port = s.child("port").getValue(Long::class.java)?.toInt() ?: 8080
                lastChange = SystemClock.elapsedRealtime()
                val bat = s.child("bat").getValue(Long::class.java)
                val net = s.child("net").getValue(String::class.java) ?: "?"
                info = "rover ${if (online) "online" else "offline"}, baterai ${bat ?: "?"}%, jaringan $net"
            })
        }
    }

    /** Online dan heartbeat masih baru (kamera kirim tiap 5 detik). */
    fun fresh(): Boolean = online && SystemClock.elapsedRealtime() - lastChange < 15_000

    fun stop() {
        stopped = true
        listener?.let { ref?.removeEventListener(it) }
    }
}
