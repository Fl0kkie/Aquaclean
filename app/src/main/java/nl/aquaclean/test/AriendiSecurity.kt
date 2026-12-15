package nl.aquaclean.test

/**
 * Kotlin-vertaling van AriendiSecurity.py uit jens62/geberit-aquaclean
 * (MIT-licentie). Alleen de handshake wordt hier gebruikt: na een
 * geslaagde handshake wordt de verbinding verbroken. Er wordt niets
 * naar de wc geschreven buiten de handshake-stappen zelf.
 *
 * Wire-formaat per frame:
 *   [0x00] [COBS(hdlc_ctrl + security_payload + CRC16_Kermit_LE)] [0x00]
 */

import java.security.KeyPairGenerator
import java.security.KeyFactory
import java.security.PublicKey
import java.security.spec.NamedParameterSpec
import java.security.spec.XECPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.math.BigInteger
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.experimental.xor

private const val SEC_VERSION_REQ = 0x00
private const val SEC_VERSION_RESP = 0x01
private const val SEC_EP_REQ = 0x10
private const val SEC_EP_RESP = 0x11
private const val SEC_KE_REQ = 0x12
private const val SEC_KE_RESP = 0x13
private const val SEC_ENCRYPTED = 0x20

private const val HDLC_SABM_TYPE = 7
private const val HDLC_UA_TYPE = 12

// Zelfde XOR-opslag als in de Python-bron (aquacleanBridgeId), zodat de
// uitkomst niet als los, doorzoekbaar getal in de broncode staat.
private val BID_MASK = byteArrayOf(
    0x4E, 0xB3.toByte(), 0x27, 0xF0.toByte(), 0x5C, 0x91.toByte(), 0xA8.toByte(), 0x3D,
    0x76, 0xC5.toByte(), 0x0F, 0xE2.toByte(), 0x93.toByte(), 0x1A, 0x68, 0x54
)
private val BID_STORED = byteArrayOf(
    0x9F.toByte(), 0x92.toByte(), 0xAD.toByte(), 0x79, 0xAA.toByte(), 0x9B.toByte(), 0x6A, 0xA9.toByte(),
    0x5B, 0x81.toByte(), 0x2F, 0x9B.toByte(), 0xE7.toByte(), 0x4A, 0xFF.toByte(), 0xEA.toByte()
)
private val aquacleanBridgeId: ByteArray =
    ByteArray(16) { i -> (BID_STORED[i] xor BID_MASK[i]) }

fun crc16Kermit(data: ByteArray): Int {
    var crc = 0
    for (b in data) {
        crc = crc xor (b.toInt() and 0xFF)
        repeat(8) {
            crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8408 else crc ushr 1
        }
    }
    return crc and 0xFFFF
}

fun cobsEncode(data: ByteArray): ByteArray {
    val out = ArrayList<Byte>(data.size + data.size / 254 + 2)
    var codePos = 0
    out.add(0) // placeholder
    var code = 1
    for (b in data) {
        if (b.toInt() == 0) {
            out[codePos] = code.toByte()
            codePos = out.size
            out.add(0)
            code = 1
        } else {
            out.add(b)
            code++
            if (code == 0xFF) {
                out[codePos] = code.toByte()
                codePos = out.size
                out.add(0)
                code = 1
            }
        }
    }
    out[codePos] = code.toByte()
    return out.toByteArray()
}

fun cobsDecode(data: ByteArray): ByteArray {
    val out = ArrayList<Byte>(data.size)
    var i = 0
    while (i < data.size) {
        val code = data[i].toInt() and 0xFF
        if (code == 0) throw IllegalArgumentException("COBS: unexpected 0x00")
        i++
        for (k in 0 until code - 1) {
            if (i >= data.size) throw IllegalArgumentException("COBS: truncated")
            out.add(data[i]); i++
        }
        if (code != 0xFF && i < data.size) out.add(0)
    }
    return out.toByteArray()
}

/** RFC 5869 HKDF-SHA256 met info = leeg, zoals al.cs. */
fun hkdfSha256(ikm: ByteArray, salt: ByteArray, length: Int): ByteArray {
    val hmac = Mac.getInstance("HmacSHA256")
    hmac.init(SecretKeySpec(salt, "HmacSHA256"))
    val prk = hmac.doFinal(ikm)

    val hmac2 = Mac.getInstance("HmacSHA256")
    hmac2.init(SecretKeySpec(prk, "HmacSHA256"))
    val out = ByteArray(length)
    var prev = ByteArray(0)
    var pos = 0
    var counter = 1
    while (pos < length) {
        hmac2.init(SecretKeySpec(prk, "HmacSHA256"))
        hmac2.update(prev)
        hmac2.update(counter.toByte())
        val t = hmac2.doFinal()
        val n = minOf(t.size, length - pos)
        System.arraycopy(t, 0, out, pos, n)
        pos += n
        prev = t
        counter++
    }
    return out
}

private fun aesEcbEncryptBlock(key: ByteArray, block: ByteArray): ByteArray {
    val c = Cipher.getInstance("AES/ECB/NoPadding")
    c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
    return c.doFinal(block)
}

private fun leftShift1(b: ByteArray): ByteArray {
    val out = ByteArray(b.size)
    var carry = 0
    for (i in b.size - 1 downTo 0) {
        val v = (b[i].toInt() and 0xFF)
        out[i] = ((v shl 1) or carry).toByte()
        carry = (v ushr 7) and 1
    }
    return out
}

/** RFC 4493 AES-CMAC, zoals aj.a(key, data). */
fun aesCmac(key: ByteArray, data: ByteArray): ByteArray {
    val zero = ByteArray(16)
    val l = aesEcbEncryptBlock(key, zero)
    val rb = 0x87
    fun xorLast(b: ByteArray): ByteArray {
        val r = b.copyOf()
        r[15] = (r[15].toInt() xor rb).toByte()
        return r
    }
    val k1 = if ((l[0].toInt() and 0x80) == 0) leftShift1(l) else xorLast(leftShift1(l))
    val k2 = if ((k1[0].toInt() and 0x80) == 0) leftShift1(k1) else xorLast(leftShift1(k1))

    val n = (data.size + 15) / 16
    val lastBlockComplete: Boolean
    val blockCount: Int
    if (data.isEmpty()) {
        blockCount = 1; lastBlockComplete = false
    } else {
        lastBlockComplete = data.size % 16 == 0
        blockCount = n
    }

    val padded = ByteArray(blockCount * 16)
    System.arraycopy(data, 0, padded, 0, data.size)
    if (!lastBlockComplete) {
        padded[data.size] = 0x80.toByte()
    }
    val lastBlock = padded.copyOfRange((blockCount - 1) * 16, blockCount * 16)
    val m_last = if (lastBlockComplete) {
        ByteArray(16) { i -> (lastBlock[i] xor k1[i]) }
    } else {
        ByteArray(16) { i -> (lastBlock[i] xor k2[i]) }
    }

    var x = ByteArray(16)
    for (i in 0 until blockCount - 1) {
        val block = padded.copyOfRange(i * 16, i * 16 + 16)
        val xored = ByteArray(16) { j -> (x[j] xor block[j]) }
        x = aesEcbEncryptBlock(key, xored)
    }
    val xored = ByteArray(16) { j -> (x[j] xor m_last[j]) }
    return aesEcbEncryptBlock(key, xored)
}

/** AES-CTR, handmatig ECB-gebaseerd, zoals aj.cs: teller = laatste 4 bytes van nonce2. */
class AesCtrState(private val key: ByteArray, nonce2: ByteArray) {
    private val counter = nonce2.copyOf()
    private var ks = ByteArray(16)
    private var pos = 0

    init {
        ks = aesEcbEncryptBlock(key, counter)
        incCounter()
    }

    private fun incCounter() {
        var c = ((counter[12].toInt() and 0xFF) shl 24) or
            ((counter[13].toInt() and 0xFF) shl 16) or
            ((counter[14].toInt() and 0xFF) shl 8) or
            (counter[15].toInt() and 0xFF)
        c = (c + 1)
        counter[12] = (c ushr 24).toByte()
        counter[13] = (c ushr 16).toByte()
        counter[14] = (c ushr 8).toByte()
        counter[15] = c.toByte()
    }

    private fun nextBlock() {
        ks = aesEcbEncryptBlock(key, counter)
        pos = 0
        incCounter()
    }

    fun process(data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        for (i in data.indices) {
            if (pos >= 16) nextBlock()
            out[i] = (data[i].toInt() xor ks[pos].toInt()).toByte()
            pos++
        }
        return out
    }
}

data class Frame(val isIFrame: Boolean, val ctrl: Int, val payload: ByteArray)

/** Ble20-commandobytes die nodig zijn voor de sessie-initialisatie (geen douche-commando's). */
object Ble20Cmd {
    const val READ_CMD = 0x10
    const val READ_ANS = 0x11
    const val READ_ERROR = 0x12
    const val WRITE_CMD = 0x20
    const val WRITE_ACK = 0x21
    const val WRITE_ERROR = 0x22
    const val NOTIFY_ENABLE = 0x30
    const val NOTIFY_DISABLE = 0x31
    const val NOTIFY_ACK = 0x32
    const val NOTIFY_ERROR = 0x33
    const val NOTIFY_DATA = 0x34
    const val CAPABILITIES_CMD = 0xFD
    const val CAPABILITIES_ACK = 0xFE
    const val EVENT_STORAGE_INVENTORY = 0x50
    const val EVENT_STORAGE_INVENTORY_COUNT = 0x51
    const val EVENT_STORAGE_INVENTORY_DATA = 0x52
}

/** DataPoint-ID's voor de anal-douche, uit docs/developer/alba-dpid-reference.md. */
object DpId {
    const val START_STOP_ANAL_SHOWER = 563          // write: 0=stop, 1=start
    const val ANAL_SHOWER_STATUS = 564              // read/notify: 0-7, zie SHOWER_STATUS_LABELS
    const val USER_DETECTION_STATUS = 607           // read/notify: 0/1, zit iemand erop
    const val SET_ACTIVE_ANAL_SPRAY_INTENSITY = 570 // write: 0-4 (Level 1-5)
    const val SET_ACTIVE_ANAL_SPRAY_ARM_POSITION = 572 // write: 0-4 (Positie 1-5)
    const val SET_ACTIVE_SHOWER_WATER_TEMPERATURE = 574 // write: 0-5 (0=uit, 1-5=niveau)
    const val SET_ACTIVE_ANAL_SPRAY_ARM_OSCILLATION = 576 // write: 0/1
}

val SHOWER_STATUS_LABELS = mapOf(
    0 to "Fout", 1 to "Uitgeschakeld", 2 to "Gereed", 3 to "Voorspoelen",
    4 to "Arm schuift uit", 5 to "Doucht", 6 to "Arm trekt in", 7 to "Naspoelen"
)

class HandshakeFailure(msg: String) : Exception(msg)

/**
 * Poort van AriendiSecurity.py — alleen de handshake-stappen.
 * sendFn schrijft ruwe ATT-bytes (WRITE_NO_RESPONSE) naar 559eb001.
 * Roep feedAttBytes() aan vanuit de notify-callback op 559eb002.
 */
class AriendiSecurity {
    private val rxFrames = Channel<Frame>(capacity = Channel.UNLIMITED)
    private val plaintextFrames = Channel<ByteArray>(capacity = Channel.UNLIMITED)
    private var rxBuf = ByteArray(0)
    private var innerCobsBuf = ByteArray(0)
    private var txSeq = 0
    private var rxAck = 0

    var rxCipher: AesCtrState? = null
        private set
    var txCipher: AesCtrState? = null
        private set
    var handshakeDone = false
        private set

    fun reset() {
        rxBuf = ByteArray(0)
        innerCobsBuf = ByteArray(0)
        txSeq = 0
        rxAck = 0
        rxCipher = null
        txCipher = null
        handshakeDone = false
    }

    private fun uCtrl(type: Int) = ((type shl 3) and 0xE0) or ((type shl 2) and 0x0C) or 0x03
    private fun iCtrl() = ((rxAck shl 5) and 0xE0) or ((txSeq shl 1) and 0x0E)
    private fun sCtrlRr() = ((rxAck shl 5) and 0xE0) or 0x01

    private fun buildAtt(ctrl: Int, payload: ByteArray): ByteArray {
        val raw = byteArrayOf(ctrl.toByte()) + payload
        val crc = crc16Kermit(raw)
        val withCrc = raw + byteArrayOf((crc and 0xFF).toByte(), ((crc ushr 8) and 0xFF).toByte())
        return byteArrayOf(0) + cobsEncode(withCrc) + byteArrayOf(0)
    }

    private fun attU(type: Int) = buildAtt(uCtrl(type), ByteArray(0))
    private fun attI(payload: ByteArray): ByteArray {
        val att = buildAtt(iCtrl(), payload)
        txSeq = (txSeq + 1) % 8
        return att
    }
    private fun attSRr() = buildAtt(sCtrlRr(), ByteArray(0))

    /** Roep dit aan met elke ruwe notificatie-byte-array van 559eb002. */
    fun feedAttBytes(data: ByteArray) {
        rxBuf += data
        while (true) {
            if (rxBuf.isEmpty() || rxBuf[0].toInt() != 0) {
                val idx = rxBuf.indexOf(0)
                if (idx == -1) { rxBuf = ByteArray(0); return }
                rxBuf = rxBuf.copyOfRange(idx, rxBuf.size)
            }
            if (rxBuf.isEmpty()) return
            val end = rxBuf.copyOfRange(1, rxBuf.size).indexOf(0).let { if (it == -1) -1 else it + 1 }
            if (end == -1) return // onvolledig frame, wacht op meer data

            val cobsContent = rxBuf.copyOfRange(1, end)
            rxBuf = rxBuf.copyOfRange(end, rxBuf.size)
            if (cobsContent.isEmpty()) continue

            val decoded = try { cobsDecode(cobsContent) } catch (e: Exception) { continue }
            if (decoded.size < 3) continue

            val crcRecv = (decoded[decoded.size - 2].toInt() and 0xFF) or
                ((decoded[decoded.size - 1].toInt() and 0xFF) shl 8)
            val crcCalc = crc16Kermit(decoded.copyOfRange(0, decoded.size - 2))
            if (crcRecv != crcCalc) continue

            val ctrl = decoded[0].toInt() and 0xFF
            val hdlcPayload = decoded.copyOfRange(1, decoded.size - 2)

            if ((ctrl and 0x01) == 0) { // I-frame
                val peerNs = (ctrl ushr 1) and 0x07
                rxAck = (peerNs + 1) % 8
                if (handshakeDone) {
                    if (hdlcPayload.isNotEmpty() && (hdlcPayload[0].toInt() and 0xFF) == SEC_ENCRYPTED) {
                        val decrypted = rxCipher!!.process(hdlcPayload.copyOfRange(1, hdlcPayload.size))
                        feedInnerCobs(decrypted).forEach { plaintextFrames.trySend(it) }
                    }
                } else {
                    rxFrames.trySend(Frame(true, ctrl, hdlcPayload))
                }
            } else if ((ctrl and 0x03) == 0x03) { // U-frame
                rxFrames.trySend(Frame(false, ctrl, hdlcPayload))
            }
            // S-frames: niets te doen
        }
    }

    /**
     * Streaming binnenste-COBS-decoder voor ontsleutelde bytes: ...[0x00][COBS(payload+CRC16_LE)][0x00]...
     * Een frame kan over twee opeenvolgende versleutelde pakketjes verdeeld zijn,
     * vandaar het persistente buffer (zelfde aanpak als _feed_inner_cobs in Python).
     */
    private fun feedInnerCobs(data: ByteArray): List<ByteArray> {
        val results = ArrayList<ByteArray>()
        innerCobsBuf += data
        while (true) {
            val idx = innerCobsBuf.indexOf(0)
            if (idx == -1) return results
            if (idx == 0) {
                innerCobsBuf = innerCobsBuf.copyOfRange(1, innerCobsBuf.size)
                continue
            }
            val frameBytes = innerCobsBuf.copyOfRange(0, idx)
            innerCobsBuf = innerCobsBuf.copyOfRange(idx + 1, innerCobsBuf.size)
            val decoded = try { cobsDecode(frameBytes) } catch (e: Exception) { continue }
            if (decoded.size < 2) continue
            val crcRecv = (decoded[decoded.size - 2].toInt() and 0xFF) or
                ((decoded[decoded.size - 1].toInt() and 0xFF) shl 8)
            val crcCalc = crc16Kermit(decoded.copyOfRange(0, decoded.size - 2))
            if (crcRecv == crcCalc) results.add(decoded.copyOfRange(0, decoded.size - 2))
        }
    }

    /** Versleutelt en verpakt één Ble20-payload (bv. [0xFD] voor CapabilitiesCmd) tot ruwe ATT-bytes. */
    fun wrapForSend(geberitPayload: ByteArray): ByteArray {
        val crc = crc16Kermit(geberitPayload)
        val withCrc = geberitPayload + byteArrayOf((crc and 0xFF).toByte(), ((crc ushr 8) and 0xFF).toByte())
        val innerFrame = byteArrayOf(0) + cobsEncode(withCrc) + byteArrayOf(0)
        val ciphertext = txCipher!!.process(innerFrame)
        return attI(byteArrayOf(SEC_ENCRYPTED.toByte()) + ciphertext)
    }

    /** Wacht op het volgende ontsleutelde Ble20-antwoord. */
    suspend fun awaitPlaintext(timeoutMs: Long = 5000): ByteArray =
        withTimeout(timeoutMs) { plaintextFrames.receive() }

    private fun ByteArray.indexOf(value: Int): Int {
        for (i in indices) if ((this[i].toInt() and 0xFF) == value) return i
        return -1
    }

    private suspend fun awaitUFrame(expectedCtrl: Int, timeoutMs: Long = 5000) {
        withTimeout(timeoutMs) {
            while (true) {
                val f = rxFrames.receive()
                if (!f.isIFrame && f.ctrl == expectedCtrl) return@withTimeout
            }
        }
    }

    private suspend fun awaitISecurity(expectedType: Int, timeoutMs: Long = 5000): ByteArray {
        return withTimeout(timeoutMs) {
            while (true) {
                val f = rxFrames.receive()
                if (f.isIFrame && f.payload.isNotEmpty() &&
                    (f.payload[0].toInt() and 0xFF) == expectedType
                ) return@withTimeout f.payload
            }
            @Suppress("UNREACHABLE_CODE")
            throw HandshakeFailure("onbereikbaar")
        }
    }

    /**
     * Voert de volledige Arendi-handshake uit, één keer.
     * sendFn: suspend-functie die ruwe ATT-bytes naar 559eb001 schrijft.
     * log: optionele callback voor voortgangsregels.
     */
    suspend fun performHandshake(sendFn: suspend (ByteArray) -> Unit, log: (String) -> Unit = {}) {
        txSeq = 0
        rxAck = 0

        log("SABM ->")
        sendFn(attU(HDLC_SABM_TYPE))
        awaitUFrame(uCtrl(HDLC_UA_TYPE))
        log("<- UA")

        log("Version Request ->")
        sendFn(attI(byteArrayOf(SEC_VERSION_REQ.toByte())))
        awaitISecurity(SEC_VERSION_RESP)
        log("<- Version Response")

        log("EP Request ->")
        sendFn(attI(byteArrayOf(SEC_EP_REQ.toByte())))
        val ep = awaitISecurity(SEC_EP_RESP)
        if (ep.size < 33) throw HandshakeFailure("EP Response te kort (${ep.size})")
        val nonce1 = ep.copyOfRange(1, 17)
        val nonce2 = ep.copyOfRange(17, 33)
        log("<- EP Response nonce1=${nonce1.toHex()} nonce2=${nonce2.toHex()}")

        val authKey = hkdfSha256(aquacleanBridgeId, nonce1, 16)

        val kpg = KeyPairGenerator.getInstance("XDH")
        // Android's XDH-implementatie ondersteunt initialize(AlgorithmParameterSpec)
        // niet; hier moet de sleutelgrootte in bits worden gegeven (255 = X25519).
        kpg.initialize(255)
        val kp = kpg.generateKeyPair()
        val clientPublic = xecPublicKeyToRaw(kp.public)
        val clientCmac = aesCmac(authKey, clientPublic)

        log("KE Request ->")
        val keReq = byteArrayOf(SEC_KE_REQ.toByte()) + clientPublic + clientCmac + byteArrayOf(0x00)
        sendFn(attI(keReq))
        val ke = awaitISecurity(SEC_KE_RESP)
        if (ke.size < 49) throw HandshakeFailure("KE Response te kort (${ke.size})")
        val serverPublicBytes = ke.copyOfRange(1, 33)
        val serverCmacBytes = ke.copyOfRange(33, 49)
        log("<- KE Response server_pub=${serverPublicBytes.toHex().take(16)}...")

        val expectedCmac = aesCmac(authKey, serverPublicBytes)
        if (!expectedCmac.contentEquals(serverCmacBytes)) {
            throw HandshakeFailure("server CMAC klopt niet — authenticatie mislukt")
        }
        log("server CMAC geverifieerd OK")

        val serverPubKey = rawToXecPublicKey(serverPublicBytes)
        val ka = KeyAgreement.getInstance("XDH")
        ka.init(kp.private)
        ka.doPhase(serverPubKey, true)
        val sharedSecret = ka.generateSecret()

        val keyMaterial = hkdfSha256(sharedSecret, nonce1, 32)
        val rxKey = keyMaterial.copyOfRange(0, 16)
        val txKey = keyMaterial.copyOfRange(16, 32)

        rxCipher = AesCtrState(rxKey, nonce2)
        txCipher = AesCtrState(txKey, nonce2)

        sendFn(attSRr())
        handshakeDone = true
        log("Handshake voltooid — sessiesleutels afgeleid")
    }
}

private fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it) }

/**
 * X25519-publieke sleutel (32 ruwe little-endian bytes, RFC 7748 / zoals
 * cryptography's public_bytes_raw() in de Python-bron) uit een PublicKey
 * halen via de platform-KeySpec, niet via de X.509-encoding.
 */
private fun xecPublicKeyToRaw(pub: PublicKey): ByteArray {
    val kf = KeyFactory.getInstance("XDH")
    val spec = kf.getKeySpec(pub, XECPublicKeySpec::class.java)
    val uBytesBE = spec.u.toByteArray() // big-endian, kan een kop-nul hebben
    val raw = ByteArray(32)
    val n = minOf(uBytesBE.size, 32)
    // naar little-endian, precies 32 bytes, kopnullen/-tekens weggelaten
    for (i in 0 until n) raw[i] = uBytesBE[uBytesBE.size - 1 - i]
    return raw
}

// Vaste X.509 SubjectPublicKeyInfo-kop voor een ruwe X25519-sleutel (RFC 8410,
// OID 1.3.101.110): SEQUENCE { SEQUENCE { OID }, BIT STRING (32 bytes) }.
private val X25519_X509_HEADER = byteArrayOf(
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00
)

/**
 * Omgekeerde van xecPublicKeyToRaw: 32 ruwe little-endian bytes terug naar een
 * PublicKey. Dit gaat via X509EncodedKeySpec in plaats van XECPublicKeySpec,
 * want op sommige Android-toestellen (desugaring van de nieuwere
 * java.security.spec-klassen bij minSdk < 33) levert XECPublicKeySpec twee
 * niet-identieke klassen met dezelfde naam op, wat een ClassCastException-
 * achtige fout geeft ("Must use XECPublicKeySpec... was XECPublicKeySpec").
 * X509EncodedKeySpec is al veel langer onderdeel van Android en heeft dat
 * probleem niet.
 */
private fun rawToXecPublicKey(raw: ByteArray): PublicKey {
    require(raw.size == 32) { "X25519 publieke sleutel moet 32 bytes zijn" }
    val kf = KeyFactory.getInstance("XDH")
    val der = X25519_X509_HEADER + raw
    return kf.generatePublic(X509EncodedKeySpec(der))
}
