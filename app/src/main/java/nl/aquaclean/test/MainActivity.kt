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

@SuppressLint("MissingPermission")
class MainActivity : Activity() {

    private val serviceFd48 = ParcelUuid.fromString("0000fd48-0000-1000-8000-00805f9b34fb")
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private val handler = Handler(Looper.getMainLooper())
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 96, 32, 32)
        }
        val scanBtn = Button(this).apply {
            text = "Scan en verbind"
            setOnClickListener { startScan() }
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
            gatt = r.device.connectGatt(this@MainActivity, false, gattCb, BluetoothDevice.TRANSPORT_LE)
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

    override fun onDestroy() {
        super.onDestroy()
        gatt?.close()
    }
}
