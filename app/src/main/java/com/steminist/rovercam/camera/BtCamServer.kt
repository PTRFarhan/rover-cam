package com.steminist.rovercam.camera

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import com.steminist.rovercam.common.Proto
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Mode BLUETOOTH (RFCOMM). Bandwidth Bluetooth Classic kecil, jadi dikirim JPEG setengah resolusi
 * dengan fps rendah. Format paket: 'R' 'C' [panjang int32 big-endian] [byte JPEG].
 * Hanya untuk viewer aplikasi Android (browser tidak bisa Bluetooth Classic).
 */
@SuppressLint("MissingPermission")
class BtCamServer(private val ctx: Context, private val hub: FrameHub) {
    @Volatile private var running = false
    private var server: BluetoothServerSocket? = null
    private val sockets: MutableSet<BluetoothSocket> = Collections.newSetFromMap(ConcurrentHashMap())
    @Volatile var state = "mati"; private set
    val viewers: Int get() = hub.lo.clients.get()

    fun start(): Boolean {
        val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null) { state = "tidak ada Bluetooth"; return false }
        if (!adapter.isEnabled) { state = "Bluetooth mati"; return false }
        running = true
        thread(name = "bt-accept", isDaemon = true) {
            try {
                val ss = adapter.listenUsingInsecureRfcommWithServiceRecord("RoverCam", Proto.BT_UUID)
                server = ss
                state = "menunggu (${adapter.name ?: "HP ini"})"
                while (running) {
                    val s = ss.accept()
                    sockets.add(s)
                    thread(isDaemon = true) { serve(s) }
                }
            } catch (e: IOException) {
                if (running) { state = "error: ${e.message}"; Log.w(TAG, "accept", e) }
            } catch (e: SecurityException) {
                state = "izin Bluetooth ditolak"
            }
        }
        return true
    }

    private fun serve(s: BluetoothSocket) {
        hub.lo.clients.incrementAndGet()
        try {
            val out = DataOutputStream(BufferedOutputStream(s.outputStream, 16 * 1024))
            var last = hub.lo.currentSeq()
            while (running) {
                val f = hub.lo.await(last, 2000) ?: continue
                last = f.first
                out.writeByte('R'.code); out.writeByte('C'.code)
                out.writeInt(f.second.size)
                out.write(f.second)
                out.flush()
            }
        } catch (_: IOException) {
        } finally {
            hub.lo.clients.decrementAndGet()
            sockets.remove(s)
            try { s.close() } catch (_: IOException) {}
        }
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: IOException) {}
        sockets.forEach { try { it.close() } catch (_: IOException) {} }
        sockets.clear()
        state = "mati"
    }

    companion object { private const val TAG = "BtCamServer" }
}
