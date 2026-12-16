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
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.ArrayDeque
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

@SuppressLint("MissingPermission")
class MainActivity : Activity() {

    private val serviceFd48 = ParcelUuid.fromString("0000fd48-0000-1000-8000-00805f9b34fb")
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private val handler = Handler(Looper.getMainLooper())
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null

    // --- diagnosepad: eenmalige handshake-test / status+toggle-test (0.3-0.5) ---
    private var handshakeMode = false
    private var doShowerToggle = false
    private var persistentSession = false // true = sessie blijft open i.p.v. direct loskoppelen
    private var handshakeGatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private val security = AriendiSecurity()
    private val scope = CoroutineScope(Dispatchers.Main + Job())

    // --- echte, persistente sessie (0.6) ---
    private var sessionGatt: BluetoothGatt? = null
    private var lastShowerStatus = -1
    private var lastUserSitting = false
    private val responseFrames = kotlinx.coroutines.channels.Channel<ByteArray>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    private var pollJob: Job? = null

    // UI-elementen van de echte bediening
    private lateinit var connectSessionBtn: Button
    private lateinit var disconnectSessionBtn: Button
    private lateinit var statusText: TextView
    private lateinit var startStopBtn: Button
    private lateinit var oscSwitch: Switch
    private lateinit var posLabel: TextView
    private lateinit var posSeek: SeekBar
    private lateinit var intLabel: TextView
    private lateinit var intSeek: SeekBar
    private lateinit var tempLabel: TextView
    private lateinit var tempSeek: SeekBar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 96, 32, 32)
        }

        // --- diagnoseknoppen (blijven staan, handig bij problemen) ---
        val scanBtn = Button(this).apply {
            text = "Scan en verbind (alleen lezen)"
            setOnClickListener { handshakeMode = false; doShowerToggle = false; persistentSession = false; startScan() }
        }
        val handshakeBtn = Button(this).apply {
            text = "Handshake-test (1x, daarna loskoppelen)"
            setOnClickListener { handshakeMode = true; doShowerToggle = false; persistentSession = false; startScan() }
        }
        val toggleBtn = Button(this).apply {
            text = "Douchestatus lezen + AAN/UIT schakelen (1x, schrijft naar de wc!)"
            setOnClickListener { handshakeMode = true; doShowerToggle = true; persistentSession = false; startScan() }
        }

        val sectionLabel = TextView(this).apply {
            text = "\n--- Echte bediening (verbinding blijft open) ---"
            setPadding(0, 32, 0, 8)
        }

        connectSessionBtn = Button(this).apply {
            text = "Sessie starten (blijft verbonden)"
            setOnClickListener {
                handshakeMode = true; doShowerToggle = false; persistentSession = true
                startScan()
            }
        }
        disconnectSessionBtn = Button(this).apply {
            text = "Sessie loskoppelen"
            isEnabled = false
            setOnClickListener { sessionGatt?.disconnect() }
        }
        statusText = TextView(this).apply {
            text = "Status: (nog niet verbonden)"
            textSize = 16f
            setPadding(0, 16, 0, 8)
        }
        startStopBtn = Button(this).apply {
            text = "Start/Stop douche"
            isEnabled = false
            setOnClickListener { onStartStopClicked() }
        }
        oscSwitch = Switch(this).apply {
            text = "Oscillerende douche"
            isEnabled = false
            setOnCheckedChangeListener { _, checked ->
                if (!isPressed) return@setOnCheckedChangeListener
                writeSliderValue("oscillatie", DpId.SET_ACTIVE_ANAL_SPRAY_ARM_OSCILLATION, if (checked) 1 else 0)
            }
        }

        posLabel = TextView(this).apply { text = "Armpositie: -" }
        posSeek = makeSeekBar(max = 4, label = "Armpositie", dpId = DpId.SET_ACTIVE_ANAL_SPRAY_ARM_POSITION) { posLabel.text = it }
        intLabel = TextView(this).apply { text = "Straalsterkte: -" }
        intSeek = makeSeekBar(max = 4, label = "Straalsterkte", dpId = DpId.SET_ACTIVE_ANAL_SPRAY_INTENSITY) { intLabel.text = it }
        tempLabel = TextView(this).apply { text = "Watertemperatuur: -" }
        tempSeek = makeSeekBar(max = 5, label = "Watertemperatuur", dpId = DpId.SET_ACTIVE_SHOWER_WATER_TEMPERATURE) { tempLabel.text = it }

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
        root.addView(sectionLabel)
        root.addView(connectSessionBtn)
        root.addView(disconnectSessionBtn)
        root.addView(statusText)
        root.addView(startStopBtn)
        root.addView(oscSwitch)
        root.addView(posLabel)
        root.addView(posSeek)
        root.addView(intLabel)
        root.addView(intSeek)
        root.addView(tempLabel)
        root.addView(tempSeek)
        root.addView(copyBtn)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        log("Klaar. Zit je op de wc en is de Geberit-app volledig afgesloten? Tik dan op Scan.")
    }

    private fun makeSeekBar(max: Int, label: String, dpId: Int, onChange: (String) -> Unit): SeekBar {
        return SeekBar(this).apply {
            this.max = max
            isEnabled = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, value: Int, fromUser: Boolean) {
                    onChange("$label: $value")
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {
                    writeSliderValue(label, dpId, sb.progress)
                }
            })
        }
    }

    private fun writeSliderValue(label: String, dpId: Int, value: Int) {
        val g = sessionGatt
        if (g == null) {
            log("[sessie] geen actieve verbinding, $label niet verstuurd")
            return
        }
        scope.launch {
            try {
                ble20Write(g, dpId, byteArrayOf(value.toByte()))
                log("[sessie] $label -> $value verstuurd")
            } catch (e: Exception) {
                log("[sessie] $label schrijven mislukt: ${e.message}")
            }
        }
    }

    private fun onStartStopClicked() {
        val g = sessionGatt ?: return
        scope.launch {
            try {
                val running = lastShowerStatus >= 3
                val newVal = if (running) 0 else 1
                log("[sessie] WriteCmd DP_START_STOP_ANAL_SHOWER <- $newVal")
                ble20Write(g, DpId.START_STOP_ANAL_SHOWER, byteArrayOf(newVal.toByte()))
                log("[sessie] WriteAck ontvangen; status komt via notificatie binnen")
            } catch (e: Exception) {
                log("[sessie] Start/Stop schrijven mislukt: ${e.message}")
            }
        }
    }

    private fun updateStatusUi() {
        val label = SHOWER_STATUS_LABELS[lastShowerStatus] ?: "onbekend"
        statusText.text = "Status: $label (${lastShowerStatus})  —  zit: ${if (lastUserSitting) "ja" else "nee"}"
        startStopBtn.text = if (lastShowerStatus >= 3) "Stop douche" else "Start douche"
    }

    private fun setSessionUiEnabled(enabled: Boolean) {
        connectSessionBtn.isEnabled = !enabled
        disconnectSessionBtn.isEnabled = enabled
        startStopBtn.isEnabled = enabled
        oscSwitch.isEnabled = enabled
        posSeek.isEnabled = enabled
        intSeek.isEnabled = enabled
        tempSeek.isEnabled = enabled
        if (!enabled) statusText.text = "Status: (niet verbonden)"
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
    // Versleutelde verbinding: handshake + Ble20, gedeeld door het
    // diagnosepad (eenmalig, dan loskoppelen) en de echte, persistente
    // sessie (blijft open totdat de gebruiker loskoppelt).
    // -------------------------------------------------------------------

    private val handshakeGattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            log("[handshake] Verbindingsstatus: status=$status nieuw=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("[handshake] Verbonden, MTU opvragen...")
                if (!g.requestMtu(185)) {
                    log("[handshake] requestMtu afgewezen, toch proberen services op te halen...")
                    g.discoverServices()
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("[handshake] Verbinding verbroken.")
                g.close()
                if (g == sessionGatt) {
                    sessionGatt = null
                    pollJob?.cancel(); pollJob = null
                    runOnUiThread { setSessionUiEnabled(false) }
                }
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
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            log("[handshake] Notify aangezet, status=$status. Handshake starten...")
            if (persistentSession) runSessionInit(g) else runHandshake(g)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            security.feedAttBytes(c.value ?: ByteArray(0))
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
        }
    }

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

    private suspend fun writeNoResponse(g: BluetoothGatt, bytes: ByteArray) {
        val chunkSize = 20
        var off = 0
        while (off < bytes.size) {
            val end = minOf(off + chunkSize, bytes.size)
            writeChunk(g, bytes.copyOfRange(off, end))
            off = end
            if (off < bytes.size) kotlinx.coroutines.delay(20)
        }
    }

    // -------------------------------------------------------------------
    // Diagnosepad: eenmalige handshake-test, daarna loskoppelen (0.3-0.5)
    // -------------------------------------------------------------------

    private fun runHandshake(g: BluetoothGatt) {
        scope.launch {
            try {
                security.performHandshake(
                    sendFn = { bytes -> writeNoResponse(g, bytes) },
                    log = { msg -> log("[handshake] $msg") }
                )
                log("[handshake] GESLAAGD. Sessiesleutels zijn afgeleid.")
                startRxLoop(g)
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

    private suspend fun runShowerToggleTest(g: BluetoothGatt) {
        val before = ble20Read(g, DpId.ANAL_SHOWER_STATUS)
        val runningBefore = ((before.getOrNull(0)?.toInt() ?: 0) and 0xFF) >= 3
        log("[shower] status vóór: ${before.toHexLog()} (loopt=$runningBefore)")

        val newVal = if (runningBefore) 0 else 1
        log("[shower] WriteCmd DP_START_STOP_ANAL_SHOWER <- $newVal")
        ble20Write(g, DpId.START_STOP_ANAL_SHOWER, byteArrayOf(newVal.toByte()))
        log("[shower] WriteAck ontvangen")

        kotlinx.coroutines.delay(500)
        val after = ble20Read(g, DpId.ANAL_SHOWER_STATUS)
        val runningAfter = ((after.getOrNull(0)?.toInt() ?: 0) and 0xFF) >= 3
        log("[shower] status na: ${after.toHexLog()} (loopt=$runningAfter)")
    }

    // -------------------------------------------------------------------
    // Echte, persistente sessie (0.6): verbinding blijft open, statusupdates
    // komen via Ble20-notificaties binnen in plaats van steeds opnieuw lezen.
    // -------------------------------------------------------------------

    private fun runSessionInit(g: BluetoothGatt) {
        scope.launch {
            try {
                security.performHandshake(
                    sendFn = { bytes -> writeNoResponse(g, bytes) },
                    log = { msg -> log("[sessie] $msg") }
                )
                log("[sessie] Handshake geslaagd, sessiesleutels afgeleid.")
                startRxLoop(g)
                runCapabilitiesAndEventStorage(g)

                ble20EnableNotify(g, DpId.ANAL_SHOWER_STATUS)
                ble20EnableNotify(g, DpId.USER_DETECTION_STATUS)

                val st = ble20Read(g, DpId.ANAL_SHOWER_STATUS)
                lastShowerStatus = (st.getOrNull(0)?.toInt() ?: -1) and 0xFF
                val ud = ble20Read(g, DpId.USER_DETECTION_STATUS)
                lastUserSitting = (ud.getOrNull(0)?.toInt() ?: 0) != 0

                sessionGatt = g
                runOnUiThread {
                    updateStatusUi()
                    setSessionUiEnabled(true)
                }
                startPolling(g)
                log("[sessie] Actief. Notificaties + peiling lopen; bedien hierboven. Tik op 'Sessie loskoppelen' als je klaar bent.")
            } catch (e: Exception) {
                log("[sessie] Opzetten mislukt: ${e.message}")
                handler.postDelayed({ g.disconnect() }, 300)
            }
        }
    }

    /**
     * Eén centrale ontvangstlus per sessie: Ble20-NotifyData-frames gaan naar
     * handleNotifyData(), al het andere naar de op dat moment wachtende
     * aanvraag (expectFrame). Zo kunnen reads/writes en live notificaties
     * dezelfde versleutelde kanaal delen zonder elkaar te verstoren.
     */
    /**
     * Ble20-NotifyData-frames gaan meteen naar handleNotifyData(); elk ander
     * frame wordt in aankomstvolgorde in een buffer gezet. Omdat we nooit meer
     * dan één aanvraag tegelijk uitstaan hebben, is "het eerstvolgende
     * niet-Notify-frame" altijd het antwoord op onze laatste aanvraag — ook
     * als het antwoord al binnenkomt vóórdat expectFrame() is aangeroepen
     * (dat was de bug: eerder gingen zulke snelle antwoorden verloren).
     */
    private fun startRxLoop(g: BluetoothGatt) {
        scope.launch {
            while (isActive) {
                val frame = try {
                    security.awaitPlaintext(600_000)
                } catch (e: Exception) {
                    log("[rx] ontvangstlus gestopt: ${e.message}")
                    break
                }
                if (frame.isEmpty()) continue
                val cmd = frame[0].toInt() and 0xFF
                if (cmd == Ble20Cmd.NOTIFY_DATA) handleNotifyData(frame)
                else responseFrames.trySend(frame)
            }
        }
    }

    private suspend fun expectFrame(timeoutMs: Long = 5000): ByteArray =
        withTimeout(timeoutMs) { responseFrames.receive() }

    /**
     * Zelfde als AlbaClient.start_polling(interval=2.5): leest periodiek
     * DP_USER_DETECTION_STATUS en DP_ANAL_SHOWER_STATUS. We hebben de
     * notificaties al aan staan (die geven de waarden sneller door), maar de
     * wc lijkt een verbinding zonder enig verkeer van onze kant snel op te
     * geven — deze peiling houdt de sessie bezig, net als de officiële app.
     */
    private fun startPolling(g: BluetoothGatt) {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                kotlinx.coroutines.delay(2500)
                try {
                    val ud = ble20Read(g, DpId.USER_DETECTION_STATUS)
                    lastUserSitting = (ud.getOrNull(0)?.toInt() ?: 0) != 0
                    val st = ble20Read(g, DpId.ANAL_SHOWER_STATUS)
                    lastShowerStatus = (st.getOrNull(0)?.toInt() ?: -1) and 0xFF
                    runOnUiThread { updateStatusUi() }
                } catch (e: Exception) {
                    log("[poll] mislukt: ${e.message}")
                }
            }
        }
    }

    private fun handleNotifyData(frame: ByteArray) {
        if (frame.size < 3) return
        val (dpId, _, off) = decodeDpAddress(frame, 1)
        val value = frame.copyOfRange(off, frame.size)
        when (dpId) {
            DpId.ANAL_SHOWER_STATUS -> {
                lastShowerStatus = (value.getOrNull(0)?.toInt() ?: -1) and 0xFF
                runOnUiThread { updateStatusUi() }
                log("[notify] douchestatus=$lastShowerStatus (${SHOWER_STATUS_LABELS[lastShowerStatus] ?: "onbekend"})")
            }
            DpId.USER_DETECTION_STATUS -> {
                lastUserSitting = (value.getOrNull(0)?.toInt() ?: 0) != 0
                runOnUiThread { updateStatusUi() }
                log("[notify] gebruiker zit=$lastUserSitting")
            }
            else -> log("[notify] dp=$dpId waarde=${value.toHexLog()}")
        }
    }

    // -------------------------------------------------------------------
    // Ble20-lagen: lezen, schrijven en notify-enable van losse DataPoints,
    // en de sessie-initialisatie (CapabilitiesCmd + EventStorageInventory)
    // die de officiële app ook na elke verse verbinding doet.
    // -------------------------------------------------------------------

    private fun encodeDpAddress(dpId: Int): ByteArray {
        val lo = dpId and 0xFF
        val hi = (dpId ushr 8) and 0x7F
        return byteArrayOf(lo.toByte(), hi.toByte())
    }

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
            val frame = expectFrame(5000)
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
            val frame = expectFrame(5000)
            val cmd = frame[0].toInt() and 0xFF
            when (cmd) {
                Ble20Cmd.WRITE_ACK -> return
                Ble20Cmd.WRITE_ERROR -> throw HandshakeFailure("WriteError voor DpId $dpId")
                else -> log("[ble20] (overgeslagen frame tijdens schrijven, cmd=0x%02X)".format(cmd))
            }
        }
    }

    private suspend fun ble20EnableNotify(g: BluetoothGatt, dpId: Int) {
        val addr = encodeDpAddress(dpId)
        writeNoResponse(g, security.wrapForSend(byteArrayOf(Ble20Cmd.NOTIFY_ENABLE.toByte()) + addr))
        while (true) {
            val frame = expectFrame(5000)
            val cmd = frame[0].toInt() and 0xFF
            when (cmd) {
                Ble20Cmd.NOTIFY_ACK -> { log("[ble20] notify aan voor dp=$dpId"); return }
                Ble20Cmd.NOTIFY_ERROR -> throw HandshakeFailure("NotifyError voor DpId $dpId")
                else -> log("[ble20] (overgeslagen frame tijdens notify-enable, cmd=0x%02X)".format(cmd))
            }
        }
    }

    private fun ByteArray.toHexLog(): String =
        if (isEmpty()) "(leeg)" else joinToString(" ") { "%02X".format(it) }

    private suspend fun runCapabilitiesAndEventStorage(g: BluetoothGatt) {
        log("[ble20] CapabilitiesCmd ->")
        writeNoResponse(g, security.wrapForSend(byteArrayOf(Ble20Cmd.CAPABILITIES_CMD.toByte())))
        var flags = 0
        while (true) {
            val frame = expectFrame(5000)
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
                val frame = expectFrame(5000)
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
            log("[ble20] EventStorageInventory niet gelukt (${e.message}), ga door.")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        gatt?.close()
        handshakeGatt?.close()
        pollJob?.cancel()
        scope.cancel()
    }
}
