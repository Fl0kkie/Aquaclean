package nl.aquaclean.test

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.ArrayDeque
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

@SuppressLint("MissingPermission")
class MainActivity : Activity() {

    private val serviceFd48 = ParcelUuid.fromString("0000fd48-0000-1000-8000-00805f9b34fb")
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private val handler = Handler(Looper.getMainLooper())
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null

    // --- apart pad voor de eenmalige handshake-test (versie 0.3) ---
    private var handshakeMode = false
    private var doShowerToggle = false // true = ook echt de douche aan/uit schakelen
    private var handshakeGatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private val security = AriendiSecurity()
    private val scope = CoroutineScope(Dispatchers.Main + Job())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 96, 32, 32)
        }
        val scanBtn = Button(this).apply {
            text = "Scan en verbind (alleen lezen)"
            setOnClickListener { handshakeMode = false; doShowerToggle = false; startScan() }
        }
        val handshakeBtn = Button(this).apply {
            text = "Handshake-test (1x, daarna loskoppelen)"
            setOnClickListener { handshakeMode = true; doShowerToggle = false; startScan() }
        }
        val toggleBtn = Button(this).apply {
            text = "Douchestatus lezen + AAN/UIT schakelen (schrijft naar de wc!)"
            setOnClickListener { handshakeMode = true; doShowerToggle = true; startScan() }
        }
        val copyBtn = Button(this).apply {
            text = "Kopieer log"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("log", logView.text))
                Toast.makeText(this@MainActivity, "Gekopieerd", Toast.LENGTH_SHORT).show()
            }
        }
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
        }
        scroll = ScrollView(this).apply { addView(logView) }

        root.addView(scanBtn)
        root.addView(handshakeBtn)
        root.addView(toggleBtn)
        root.addView(copyBtn)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        log("Klaar. Zit je op de wc en is de Geberit-app volledig afgesloten? Tik dan op Scan.")
    }

    private fun log(msg: String) {
        runOnUiThread {
            logView.append(msg + "\n")
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun hasPerms(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    private fun startScan() {
        if (!hasPerms()) {
            requestPermissions(
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT), 1
            )
            return
        }
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) {
            log("Bluetooth staat uit.")
            return
        }
        gatt?.close(); gatt = null
        scanner = adapter.bluetoothLeScanner
        val filters = listOf(ScanFilter.Builder().setServiceUuid(serviceFd48).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        log("Scannen op service FD48...")
        scanner?.startScan(filters, settings, scanCb)
        handler.postDelayed({
            scanner?.stopScan(scanCb)
            log("(scan-timeout na 20 s, indien niets gevonden)")
        }, 20000)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (hasPerms()) startScan() else log("Toestemming geweigerd.")
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, r: ScanResult) {
            scanner?.stopScan(this)
            handler.removeCallbacksAndMessages(null)
            log("Gevonden: ${r.device.address} rssi=${r.rssi} naam=${r.scanRecord?.deviceName}")
            log("Verbinden...")
            if (handshakeMode) {
                security.reset()
                handshakeGatt?.close()
                handshakeGatt = r.device.connectGatt(this@MainActivity, false, handshakeGattCb, BluetoothDevice.TRANSPORT_LE)
            } else {
                gatt = r.device.connectGatt(this@MainActivity, false, gattCb, BluetoothDevice.TRANSPORT_LE)
            }
        }
        override fun onScanFailed(errorCode: Int) = log("Scan mislukt: code $errorCode")
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            log("Verbindingsstatus: status=$status nieuw=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("Verbonden, services ophalen...")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("Verbinding verbroken.")
                g.close()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            log("Services ontdekt, status=$status")
            for (s in g.services) {
                log("\nSERVICE ${s.uuid}")
                for (c in s.characteristics) {
                    log("  CHAR ${c.uuid}  [${props(c.properties)}]")
                }
            }
            log("\n--- alleen lezen, geen handshake, niets schrijven naar de wc ---")
            val base = "-0000-1000-8000-00805f9b34fb"
            for (id in listOf("2a29", "2a24", "2a25", "2a27", "2a26", "2a28")) {
                enqueueRead(g, "0000180a$base", "0000$id$base")
            }
            enqueueRead(g, "559eb100-2390-11e8-b467-0ed5f89f718b", "559eb110-2390-11e8-b467-0ed5f89f718b")
            enqueueNotify(g)
            next()
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            log("LEES ${c.uuid.toString().substring(0, 8)} status=$status  ${fmt(c.value)}")
            next()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            log("Notify aangezet op ${d.characteristic.uuid.toString().substring(0, 8)} status=$status")
            next()
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            log("NOTIFY ${c.uuid.toString().substring(0, 8)}  ${fmt(c.value)}")
        }
    }

    private val ops = ArrayDeque<() -> Unit>()

    private fun next() {
        val op = ops.poll()
        if (op == null) {
            log("--- klaar met uitlezen. Notificaties staan aan; verder gebeurt er niets. ---")
            return
        }
        op()
    }

    private fun enqueueRead(g: BluetoothGatt, svc: String, chr: String) {
        ops.add {
            val c = g.getService(UUID.fromString(svc))?.getCharacteristic(UUID.fromString(chr))
            if (c == null || !g.readCharacteristic(c)) {
                log("Lezen van ${chr.substring(0, 8)} niet gelukt of niet aanwezig")
                next()
            }
        }
    }

    private fun enqueueNotify(g: BluetoothGatt) {
        ops.add {
            val c = g.getService(UUID.fromString("0000fd48-0000-1000-8000-00805f9b34fb"))
                ?.getCharacteristic(UUID.fromString("559eb002-2390-11e8-b467-0ed5f89f718b"))
            val d = c?.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
            if (c == null || d == null) {
                log("Notify-characteristic of descriptor ontbreekt")
                next()
            } else {
                g.setCharacteristicNotification(c, true)
                @Suppress("DEPRECATION")
                d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                if (!g.writeDescriptor(d)) {
                    log("Notify aanzetten niet gelukt")
                    next()
                }
            }
        }
    }

    private fun fmt(b: ByteArray?): String {
        if (b == null) return "(leeg)"
        val hex = b.joinToString(" ") { "%02X".format(it) }
        val txt = String(b, Charsets.UTF_8).filter { it.code in 32..126 }
        return "$hex  \"$txt\""
    }

    private fun props(p: Int): String {
        val out = mutableListOf<String>()
        if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) out += "READ"
        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) out += "WRITE"
        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) out += "WRITE_NR"
        if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) out += "NOTIFY"
        if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) out += "INDICATE"
        return out.joinToString(",")
    }

    // -------------------------------------------------------------------
    // Apart pad: eenmalige Arendi-handshake, daarna meteen loskoppelen.
    // Er wordt na de handshake niets anders verstuurd (geen inventory,
    // geen capabilities, geen douche-commando's).
    // -------------------------------------------------------------------

    private val handshakeGattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            log("[handshake] Verbindingsstatus: status=$status nieuw=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("[handshake] Verbonden, MTU opvragen...")
                // Standaard-MTU geeft maar 20 bruikbare bytes per schrijfactie;
                // het KE-verzoek is ~55 bytes en zou anders stil worden afgekapt.
                if (!g.requestMtu(185)) {
                    log("[handshake] requestMtu afgewezen, toch proberen services op te halen...")
                    g.discoverServices()
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("[handshake] Verbinding verbroken.")
                g.close()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            log("[handshake] MTU onderhandeld: mtu=$mtu status=$status. Services ophalen...")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(UUID.fromString("0000fd48-0000-1000-8000-00805f9b34fb"))
            val wc = svc?.getCharacteristic(UUID.fromString("559eb001-2390-11e8-b467-0ed5f89f718b"))
            val nc = svc?.getCharacteristic(UUID.fromString("559eb002-2390-11e8-b467-0ed5f89f718b"))
            val desc = nc?.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
            if (wc == null || nc == null || desc == null) {
                log("[handshake] Vereiste characteristics ontbreken, afbreken.")
                g.disconnect()
                return
            }
            writeChar = wc
            g.setCharacteristicNotification(nc, true)
            @Suppress("DEPRECATION")
            desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            if (!g.writeDescriptor(desc)) {
                log("[handshake] Notify aanzetten niet gelukt, afbreken.")
                g.disconnect()
            }
            // runHandshake() start zodra onDescriptorWrite bevestigt dat notify aanstaat.
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            log("[handshake] Notify aangezet, status=$status. Handshake starten...")
            runHandshake(g)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            security.feedAttBytes(c.value ?: ByteArray(0))
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            // alleen voor logging/foutopsporing; de handshake wacht op notify-antwoorden
        }
    }

    /**
     * Schrijft één klein stukje (ten hoogste chunkSize bytes) zonder bevestiging.
     * Geeft true terug als de opdracht is geaccepteerd.
     */
    private fun writeChunk(g: BluetoothGatt, bytes: ByteArray): Boolean {
        val c = writeChar ?: return false
        return if (Build.VERSION.SDK_INT >= 33) {
            val rc = g.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
            if (rc != BluetoothStatusCodes.SUCCESS) {
                log("[handshake] let op: schrijven (${bytes.size} bytes) gaf code $rc, geen SUCCESS")
            }
            rc == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            @Suppress("DEPRECATION")
            c.value = bytes
            @Suppress("DEPRECATION")
            val ok = g.writeCharacteristic(c)
            if (!ok) log("[handshake] let op: schrijven (${bytes.size} bytes) gaf false terug")
            ok
        }
    }

    /**
     * Knipt een volledig ATT-frame op in stukjes van ten hoogste 20 bytes en
     * schrijft ze één voor één, zoals de officiële bridge (BluetoothLeConnector.py,
     * regel ~683-700: chunk_size=20, response=False) ook doet. De wc plakt de
     * stukjes zelf weer aan elkaar via de 0x00...0x00-COBS-afbakening.
     */
    private suspend fun writeNoResponse(g: BluetoothGatt, bytes: ByteArray) {
        val chunkSize = 20
        var off = 0
        while (off < bytes.size) {
            val end = minOf(off + chunkSize, bytes.size)
            writeChunk(g, bytes.copyOfRange(off, end))
            off = end
            if (off < bytes.size) kotlinx.coroutines.delay(20) // ruimte voor de BLE-stack tussen writes
        }
    }

    private fun runHandshake(g: BluetoothGatt) {
        scope.launch {
            try {
                security.performHandshake(
                    sendFn = { bytes -> writeNoResponse(g, bytes) },
                    log = { msg -> log("[handshake] $msg") }
                )
                log("[handshake] GESLAAGD. Sessiesleutels zijn afgeleid.")
                runCapabilitiesAndEventStorage(g)
                if (doShowerToggle) {
                    log("[shower] Status lezen en eenmalig aan/uit schakelen...")
                    runShowerToggleTest(g)
                } else {
                    log("[handshake] Klaar. Er is nog steeds niets naar de douche zelf gestuurd.")
                }
            } catch (e: Exception) {
                log("[handshake] MISLUKT: ${e.message}")
            } finally {
                log("[handshake] Loskoppelen (eenmalige test, geen herhaling).")
                handler.postDelayed({ g.disconnect() }, 300)
            }
        }
    }

    /**
     * Dezelfde twee stappen die de officiële app na elke verse verbinding doet
     * (AlbaClient.post_connect: CapabilitiesCmd + EventStorageInventory), nodig
     * om te voorkomen dat de wc deze sessie als een onbekende/ongeregistreerde
     * client behandelt. Nog steeds alleen lezen, geen douche-besturing.
     */
    private suspend fun runCapabilitiesAndEventStorage(g: BluetoothGatt) {
        log("[ble20] CapabilitiesCmd ->")
        g.let { writeNoResponse(it, security.wrapForSend(byteArrayOf(Ble20Cmd.CAPABILITIES_CMD.toByte()))) }
        var flags = 0
        while (true) {
            val frame = security.awaitPlaintext(5000)
            val cmd = frame[0].toInt() and 0xFF
            log("[ble20] <- cmd=0x%02X (%d bytes)".format(cmd, frame.size))
            if (cmd == Ble20Cmd.CAPABILITIES_ACK) {
                flags = if (frame.size > 1) (frame[1].toInt() and 0xFF) else 0
                log("[ble20] Capabilities flags=0x%02X".format(flags))
                break
            }
        }

        val extended = (flags and 0x04) != 0
        val esiPayload = if (extended) {
            byteArrayOf(Ble20Cmd.EVENT_STORAGE_INVENTORY.toByte(), 0x01)
        } else {
            byteArrayOf(Ble20Cmd.EVENT_STORAGE_INVENTORY.toByte())
        }
        log("[ble20] EventStorageInventory${if (extended) " (extended)" else ""} ->")
        try {
            writeNoResponse(g, security.wrapForSend(esiPayload))
            var remaining = -1
            while (true) {
                val frame = security.awaitPlaintext(5000)
                val cmd = frame[0].toInt() and 0xFF
                when (cmd) {
                    Ble20Cmd.EVENT_STORAGE_INVENTORY_COUNT -> {
                        remaining = if (frame.size >= 3) {
                            (frame[1].toInt() and 0xFF) or ((frame[2].toInt() and 0xFF) shl 8)
                        } else 0
                        log("[ble20] EventStorageInventoryCount=$remaining")
                        if (remaining <= 0) return
                    }
                    Ble20Cmd.EVENT_STORAGE_INVENTORY_DATA -> {
                        remaining--
                        if (remaining <= 0) return
                    }
                    else -> log("[ble20] (overgeslagen frame cmd=0x%02X)".format(cmd))
                }
            }
        } catch (e: Exception) {
            // Net als in de Python-bron (post_connect): EventStorageInventory mag
            // mislukken zonder dat de hele sessie-initialisatie als mislukt telt.
            log("[ble20] EventStorageInventory niet gelukt (${e.message}), ga door.")
        }
    }

    // -------------------------------------------------------------------
    // Ble20-lagen bovenop de versleutelde verbinding: lezen en schrijven
    // van losse DataPoints (DpId), zoals AlbaClient.toggle_anal_shower().
    // -------------------------------------------------------------------

    private fun encodeDpAddress(dpId: Int): ByteArray {
        val lo = dpId and 0xFF
        val hi = (dpId ushr 8) and 0x7F
        return byteArrayOf(lo.toByte(), hi.toByte())
    }

    /** decode_address(data, offset) uit Ble20Client.py: (dpId, instanceOrNull, nextOffset). */
    private fun decodeDpAddress(data: ByteArray, offset: Int): Triple<Int, Int?, Int> {
        val lo = data[offset].toInt() and 0xFF
        val hi = data[offset + 1].toInt() and 0xFF
        val hasInstance = (hi and 0x80) != 0
        val dpId = ((hi and 0x7F) shl 8) or lo
        return if (hasInstance) Triple(dpId, data[offset + 2].toInt() and 0xFF, offset + 3)
        else Triple(dpId, null, offset + 2)
    }

    private suspend fun ble20Read(g: BluetoothGatt, dpId: Int): ByteArray {
        val addr = encodeDpAddress(dpId)
        writeNoResponse(g, security.wrapForSend(byteArrayOf(Ble20Cmd.READ_CMD.toByte()) + addr))
        while (true) {
            val frame = security.awaitPlaintext(5000)
            val cmd = frame[0].toInt() and 0xFF
            when (cmd) {
                Ble20Cmd.READ_ANS -> {
                    val (_, _, off) = decodeDpAddress(frame, 1)
                    return frame.copyOfRange(off, frame.size)
                }
                Ble20Cmd.READ_ERROR -> throw HandshakeFailure("ReadError voor DpId $dpId")
                else -> log("[ble20] (overgeslagen frame tijdens lezen, cmd=0x%02X)".format(cmd))
            }
        }
    }

    private suspend fun ble20Write(g: BluetoothGatt, dpId: Int, value: ByteArray) {
        val addr = encodeDpAddress(dpId)
        writeNoResponse(g, security.wrapForSend(byteArrayOf(Ble20Cmd.WRITE_CMD.toByte()) + addr + value))
        while (true) {
            val frame = security.awaitPlaintext(5000)
            val cmd = frame[0].toInt() and 0xFF
            when (cmd) {
                Ble20Cmd.WRITE_ACK -> return
                Ble20Cmd.WRITE_ERROR -> throw HandshakeFailure("WriteError voor DpId $dpId")
                else -> log("[ble20] (overgeslagen frame tijdens schrijven, cmd=0x%02X)".format(cmd))
            }
        }
    }

    private fun ByteArray.toHexLog(): String =
        if (isEmpty()) "(leeg)" else joinToString(" ") { "%02X".format(it) }

    /**
     * Zelfde logica als AlbaClient.toggle_anal_shower(): leest DP_ANAL_SHOWER_STATUS
     * (564; status ≥3 = loopt), schrijft het tegenovergestelde naar
     * DP_START_STOP_ANAL_SHOWER (563), en leest daarna opnieuw om te bevestigen.
     * Dit is de enige stap die de douche echt aan- of uitzet.
     */
    private suspend fun runShowerToggleTest(g: BluetoothGatt) {
        val dpStatus = 564
        val dpStartStop = 563

        val before = ble20Read(g, dpStatus)
        val runningBefore = ((before.getOrNull(0)?.toInt() ?: 0) and 0xFF) >= 3
        log("[shower] status vóór: ${before.toHexLog()} (loopt=$runningBefore)")

        val newVal = if (runningBefore) 0 else 1
        log("[shower] WriteCmd DP_START_STOP_ANAL_SHOWER <- $newVal")
        ble20Write(g, dpStartStop, byteArrayOf(newVal.toByte()))
        log("[shower] WriteAck ontvangen")

        kotlinx.coroutines.delay(500)
        val after = ble20Read(g, dpStatus)
        val runningAfter = ((after.getOrNull(0)?.toInt() ?: 0) and 0xFF) >= 3
        log("[shower] status na: ${after.toHexLog()} (loopt=$runningAfter)")
    }

    override fun onDestroy() {
        super.onDestroy()
        gatt?.close()
        handshakeGatt?.close()
        scope.cancel()
    }
}
