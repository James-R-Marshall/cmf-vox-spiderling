package com.cmf.voxbridge

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

object BridgeBus {
    val running = MutableStateFlow(false)
    val status = MutableStateFlow("Stopped")
    val logs = MutableStateFlow<List<String>>(emptyList())

    fun log(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val next = (logs.value + "[$ts] $msg").takeLast(80)
        logs.value = next
    }
}

@SuppressLint("MissingPermission")
class VoxBleService : Service() {
    companion object {
        const val ACTION_START = "com.cmf.voxbridge.START"
        const val ACTION_STOP = "com.cmf.voxbridge.STOP"
        const val ACTION_TEST_MSG = "com.cmf.voxbridge.TEST_MSG"
        const val ACTION_UPDATE_WATCH_APP = "com.cmf.voxbridge.UPDATE_WATCH_APP"
        const val PREFS = "vox_prefs"
        const val STUB_INFO = 0x90A0
        const val STUB_BEGIN = 0x90A1
        const val STUB_DATA = 0x90A2
        const val STUB_END = 0x90A3

        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val UUID_CMD_W: UUID = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")
        val UUID_CMD_N: UUID = UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
        val UUID_SHELL_W: UUID = UUID.fromString("77d4ff01-2fe2-2334-0d35-9ccd078f529c")
        val UUID_SHELL_N: UUID = UUID.fromString("77d4ff02-2fe2-2334-0d35-9ccd078f529c")
        val UUID_DATA_N: UUID = UUID.fromString("02f00000-0000-0000-0000-00000000ffe2")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var router: AiRouter

    private var gatt: BluetoothGatt? = null
    private var cmdWriteChar: BluetoothGattCharacteristic? = null
    private var shellWriteChar: BluetoothGattCharacteristic? = null

    private val parser = CmfCrypto.FrameParser()
    private var channelKey: ByteArray? = null
    private var activeSlot: Int = 2 // Updated automatically from incoming 0xB0A6 events or PING

    private val sendMutex = Mutex()
    private val rxQueue = Channel<Pair<Int, ByteArray>>(Channel.UNLIMITED)
    private val sendAckChannel = Channel<Int>(Channel.UNLIMITED)
    @Volatile private var writeDoneDef: CompletableDeferred<Int>? = null
    @Volatile private var recordingOnWatch = false
    private var pendingAckC2: Int = 0
    private var pendingAckDef: CompletableDeferred<ByteArray>? = null
    private var shellBuf = StringBuilder()
    private var secretDef: CompletableDeferred<String>? = null
    private var subQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private var subDoneDef: CompletableDeferred<Boolean>? = null
    private var keepAliveJob: Job? = null

    // Active recording state from Watch `V1S .. V1A .. V1E`
    private val rxBlocks = mutableListOf<ByteArray>()
    private var rxSpeakFlag = true

    override fun onCreate() {
        super.onCreate()
        router = AiRouter(this)
        createNotificationChannel()
        scope.launch {
            for ((slot, msg) in rxQueue) {
                runCatching { onWatchAppMessage(slot, msg) }
                    .onFailure { BridgeBus.log("Handler error: ${it.message}") }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBridge()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TEST_MSG -> {
                scope.launch {
                    sendWatchReplyText(1, "Test ping", "Vox Android Bridge is live and linked to your watch!", emptyList())
                }
                return START_STICKY
            }
            ACTION_UPDATE_WATCH_APP -> {
                scope.launch { updateWatchAppFromTailscale() }
                return START_STICKY
            }
            else -> {
                startForeground(101, buildNotification("Connecting to CMF Watch Pro 2..."))
                if (!BridgeBus.running.value) {
                    BridgeBus.running.value = true
                    scope.launch { connectWatch() }
                }
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopBridge()
        router.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun stopBridge() {
        keepAliveJob?.cancel()
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {}
        gatt = null
        BridgeBus.running.value = false
        BridgeBus.status.value = "Stopped"
        BridgeBus.log("Bridge stopped.")
    }

    private fun findWatchDevice(adapter: BluetoothAdapter, macPref: String): BluetoothDevice? {
        val bonded = try { adapter.bondedDevices.orEmpty() } catch (_: Exception) { emptySet() }
        bonded.firstOrNull { it.address.equals(macPref, ignoreCase = true) }?.let { return it }
        bonded.firstOrNull { (it.name ?: "").startsWith("CMF Watch Pro 2", ignoreCase = true) }?.let { return it }
        return if (macPref.length == 17) {
            try { adapter.getRemoteDevice(macPref.uppercase(Locale.US)) } catch (_: Exception) { null }
        } else null
    }

    private suspend fun connectWatch() {
        val p = prefs()
        val mac = p.getString("watch_mac", "") ?: ""
        val savedHex = (p.getString("channel_key", "") ?: "").trim()
        if (savedHex.length == 32) {
            channelKey = runCatching { CmfCrypto.hexToBytes(savedHex) }.getOrNull()
        }

        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = bm.adapter
        if (adapter == null || !adapter.isEnabled) {
            BridgeBus.status.value = "Bluetooth Off"
            BridgeBus.log("Enable Bluetooth on your Android phone first.")
            return
        }

        val dev = findWatchDevice(adapter, mac)
        if (dev == null) {
            BridgeBus.status.value = "Watch not found"
            BridgeBus.log("Could not find watch $mac. Pair watch in Nothing X or enter MAC.")
            return
        }

        BridgeBus.status.value = "Connecting ${dev.address}..."
        BridgeBus.log("Connecting shared BLE GATT to ${dev.name ?: dev.address} (Channel Key K mode)...")
        gatt?.close()
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            dev.connectGatt(this, true, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            dev.connectGatt(this, true, gattCallback)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                BridgeBus.status.value = "Negotiating MTU..."
                BridgeBus.log("BLE connected! Requesting MTU 247...")
                g.requestMtu(247)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                keepAliveJob?.cancel()
                BridgeBus.status.value = "Waiting for Watch..."
                BridgeBus.log("Watch BLE disconnected (autoConnect will resume when in range).")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            BridgeBus.log("MTU negotiated: $mtu. Discovering GATT services...")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                BridgeBus.log("Service discovery failed: $status")
                return
            }
            val allChars = g.services.flatMap { it.characteristics }
            cmdWriteChar = allChars.firstOrNull { it.uuid == UUID_CMD_W }
            shellWriteChar = allChars.firstOrNull { it.uuid == UUID_SHELL_W }
            val cmdN = allChars.firstOrNull { it.uuid == UUID_CMD_N }
            val shellN = allChars.firstOrNull { it.uuid == UUID_SHELL_N }
            val dataN = allChars.firstOrNull { it.uuid == UUID_DATA_N }

            if (cmdWriteChar == null || cmdN == null) {
                BridgeBus.log("Missing CMF FFF1/FFF2 characteristics!")
                return
            }
            scope.launch {
                subDoneDef = CompletableDeferred()
                subQueue.clear()
                listOfNotNull(cmdN, shellN, dataN).forEach { subQueue.addLast(it) }
                subscribeNext(g)
                withTimeoutOrNull(6000) { subDoneDef?.await() }
                delay(500)
                initializeKeyChannel(g)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            subscribeNext(g)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writeDoneDef?.complete(status)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val bytes = characteristic.value ?: return
            handleNotify(characteristic.uuid, bytes)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleNotify(characteristic.uuid, value)
        }
    }

    private fun subscribeNext(g: BluetoothGatt) {
        val next = subQueue.removeFirstOrNull()
        if (next == null) {
            subDoneDef?.complete(true)
            return
        }
        g.setCharacteristicNotification(next, true)
        val cccd = next.getDescriptor(UUID_CCCD)
        if (cccd != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        } else {
            subscribeNext(g)
        }
    }

    private suspend fun initializeKeyChannel(g: BluetoothGatt) {
        if (channelKey == null && shellWriteChar != null) {
            BridgeBus.log("Querying AT GETSECRET over shell to cache Channel Key K...")
            shellBuf.clear()
            secretDef = CompletableDeferred()
            writeRaw(g, shellWriteChar!!, "AT GETSECRET\r\n".toByteArray(Charsets.US_ASCII))
            val hex = withTimeoutOrNull(5000) { secretDef?.await() }
            if (hex != null && hex.length == 32) {
                channelKey = CmfCrypto.hexToBytes(hex)
                prefs().edit().putString("channel_key", hex).apply()
                BridgeBus.log("Cached Channel Key K (${hex.take(6)}...): zero popups from now on!")
            } else {
                BridgeBus.log("AT GETSECRET timed out — tap 'Sync from PC' or check Channel Key K.")
                BridgeBus.status.value = "Needs Key K"
                return
            }
        }

        val key = channelKey ?: return
        // Register K listener with one PING (0x90A7)
        val pingRep = stubRequest(CmfCrypto.STUB_PING, byteArrayOf(0), timeoutMs = 3500)
        if (pingRep != null && pingRep.size >= 2 && pingRep[0].toInt() == 0) {
            val slot = pingRep[1].toInt() and 0xFF
            if (slot != 0xFF) activeSlot = slot
            BridgeBus.status.value = "Connected (Key K)"
            updateNotification("Connected to CMF Watch Pro 2 (Key K ready)")
            BridgeBus.log("Channel Key K active! Coexisting cleanly alongside Nothing X.")
        } else {
            BridgeBus.status.value = "Listening (Key K)"
            BridgeBus.log("Key K armed; waiting for vox app on watch...")
        }

        keepAliveJob?.cancel()
        keepAliveJob = scope.launch {
            while (isActive) {
                delay(if (recordingOnWatch) 220L else 12_000L)
                val rep = stubRequest(CmfCrypto.STUB_PING, byteArrayOf(0), timeoutMs = 2000)
                if (rep != null && rep.size >= 2) {
                    val rs = rep[1].toInt() and 0xFF
                    if (rs != 0xFF) activeSlot = rs
                }
            }
        }
    }

    private fun handleNotify(uuid: UUID, data: ByteArray) {
        if (uuid == UUID_SHELL_N) {
            shellBuf.append(String(data, Charsets.US_ASCII))
            val s = shellBuf.toString()
            if (s.contains("GETSECRET:") && s.contains(",OK")) {
                val hex = s.substringAfter("GETSECRET:").substringBefore(",OK").trim()
                secretDef?.complete(hex)
            }
            return
        }
        if (uuid != UUID_CMD_N) return
        val key = channelKey ?: return

        for (f in parser.feed(data)) {
            if (f.c1 != CmfCrypto.SYSTEM) continue
            // Unsolicited app EVENT (0xB0A6)
            if (f.c2 == CmfCrypto.STUB_EVENT) {
                val plain = CmfCrypto.decryptOrNull(key, f.body) ?: continue
                if (plain.size < 3) continue
                val fromSlot = plain[1].toInt() and 0xFF
                activeSlot = fromSlot
                val appMsg = plain.copyOfRange(2, plain.size)
                rxQueue.trySend(fromSlot to appMsg)
            } else if (f.c2 == pendingAckC2) {
                val plain = CmfCrypto.decryptOrNull(key, f.body) ?: continue
                pendingAckDef?.complete(plain)
            } else if (f.c2 == (CmfCrypto.STUB_SEND or 0xA000)) {
                val plain = CmfCrypto.decryptOrNull(key, f.body) ?: continue
                if (plain.isNotEmpty()) {
                    sendAckChannel.trySend(plain[0].toInt() and 0xFF)
                }
            }
        }
    }

    private suspend fun onWatchAppMessage(slot: Int, msg: ByteArray) {
        if (msg.size < 3 || msg[0] != 'V'.code.toByte() || msg[1] != '1'.code.toByte()) return
        val p = prefs()
        val tailscaleUrl = p.getString("tailscale_url", "") ?: ""
        val localAiUrl = p.getString("local_ai_url", "http://127.0.0.1:11434") ?: ""
        val localModel = p.getString("local_model", "llama3.2") ?: "llama3.2"
        val routePref = p.getString("route_pref", "auto") ?: "auto"

        when (msg[2].toInt().toChar()) {
            'P' -> {
                val mode = router.checkLinkMode(tailscaleUrl, routePref)
                sendAppPacket(slot, byteArrayOf('V'.code.toByte(), '1'.code.toByte(), 'O'.code.toByte(), mode.toByte()))
                BridgeBus.log("Watch vox opened (slot $slot) -> reported link mode ${if (mode == 1) "Tailscale PC" else "Phone AI"}")
            }
            'S' -> {
                recordingOnWatch = true
                gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                synchronized(rxBlocks) {
                    rxBlocks.clear()
                    rxSpeakFlag = msg.size >= 4 && (msg[3].toInt() and 1) != 0
                }
                BridgeBus.log("Recording started on watch (speaker=${if (rxSpeakFlag) "ON" else "OFF"})...")
            }
            'A' -> {
                if (msg.size >= 4 + AdpcmCodec.BLOCK_BYTES) {
                    val blk = msg.copyOfRange(4, msg.size)
                    synchronized(rxBlocks) { rxBlocks.add(blk) }
                }
            }
            'E' -> {
                val expected = if (msg.size >= 6) {
                    (msg[4].toInt() and 0xFF) or ((msg[5].toInt() and 0xFF) shl 8)
                } else 0
                if (expected > 0) {
                    // Drain any trailing BLE packets still in the OS notification queue
                    repeat(6) {
                        if (synchronized(rxBlocks) { rxBlocks.size } >= expected) return@repeat
                        stubRequest(CmfCrypto.STUB_PING, byteArrayOf(0), timeoutMs = 400)
                        delay(40)
                    }
                }
                recordingOnWatch = false
                val captured = synchronized(rxBlocks) { rxBlocks.toList().also { rxBlocks.clear() } }
                val wantSpeak = rxSpeakFlag
                val secs = String.format(Locale.US, "%.1f", captured.size * 0.03f)
                BridgeBus.log("Watch sent ${captured.size}/$expected ADPCM blocks (${secs}s). Querying AI...")

                val res = router.processVoiceTurn(
                    adpcmBlocks = captured,
                    speak = wantSpeak,
                    tailscaleUrl = tailscaleUrl,
                    localAiUrl = localAiUrl,
                    localModel = localModel,
                    routePref = routePref,
                    log = { BridgeBus.log(it) }
                )
                BridgeBus.log("You: ${res.transcript}")
                BridgeBus.log("AI (${res.provider}): ${res.reply}")
                sendWatchReplyText(res.linkMode, res.transcript, res.reply, res.ttsBlocks, slot)
            }
        }
    }

    private suspend fun sendWatchReplyText(
        linkMode: Int,
        transcript: String,
        reply: String,
        ttsBlocks: List<ByteArray>,
        slot: Int = activeSlot
    ) {
        // 1. Update link badge
        sendAppPacket(slot, byteArrayOf('V'.code.toByte(), '1'.code.toByte(), 'O'.code.toByte(), linkMode.toByte()))

        // 2. Send transcript ('V1Q' + <=120 UTF-8 bytes)
        val qBytes = utf8Clip(transcript, 120)
        sendAppPacket(slot, "V1Q".toByteArray(Charsets.UTF_8) + qBytes)

        // 3. Stream reply text chunks ('V1T' + idx + isLast + <=118 UTF-8 bytes)
        val chunks = utf8Chunks(reply, 118)
        for ((idx, part) in chunks.withIndex()) {
            val isLast = if (idx == chunks.lastIndex) 1 else 0
            val hdr = byteArrayOf('V'.code.toByte(), '1'.code.toByte(), 'T'.code.toByte(), idx.toByte(), isLast.toByte())
            sendAppPacket(slot, hdr + part)
            delay(18)
        }

        // 4. Stream optional 8 kHz IMA ADPCM speaker blocks ('V1W' + seq + 123B) via 3-in-flight BLE pipe!
        if (ttsBlocks.isNotEmpty()) {
            streamSpeakerBlocks(slot, ttsBlocks)
        } else {
            gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
        }
    }

    private suspend fun streamSpeakerBlocks(slot: Int, ttsBlocks: List<ByteArray>) {
        val t0 = System.currentTimeMillis()
        gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        BridgeBus.log("Streaming ${ttsBlocks.size} speaker blocks (${String.format(Locale.US, "%.1fs", ttsBlocks.size * 0.03f)}) via 3x BLE pipe...")
        try {
            sendMutex.withLock {
                val g = gatt ?: return
                val ch = cmdWriteChar ?: return
                val key = channelKey ?: return

                // Drain any stale send ACKs
                while (sendAckChannel.tryReceive().isSuccess) {}

                var i = 0
                var quiet = 0
                while (i < ttsBlocks.size) {
                    val win = if (quiet > 0) 1 else 3
                    val end = (i + win).coerceAtMost(ttsBlocks.size)
                    val batchCount = end - i

                    for (k in i until end) {
                        val blk = ttsBlocks[k]
                        val payload = ByteArray(1 + 4 + blk.size)
                        payload[0] = (slot and 0xFF).toByte()
                        payload[1] = 'V'.code.toByte()
                        payload[2] = '1'.code.toByte()
                        payload[3] = 'W'.code.toByte()
                        payload[4] = (k and 0xFF).toByte()
                        System.arraycopy(blk, 0, payload, 5, blk.size)

                        val raw = CmfCrypto.buildFrame(CmfCrypto.SYSTEM, CmfCrypto.STUB_SEND, payload, key)
                        val wDef = CompletableDeferred<Int>()
                        writeDoneDef = wDef
                        writeRaw(g, ch, raw)
                        withTimeoutOrNull(400) { wDef.await() }
                        writeDoneDef = null
                    }

                    val statuses = mutableListOf<Int>()
                    withTimeoutOrNull(2000) {
                        while (statuses.size < batchCount) {
                            statuses.add(sendAckChannel.receive())
                        }
                    }

                    val okCount = statuses.takeWhile { it == 0 }.size
                    i += okCount
                    quiet = (quiet - okCount).coerceAtLeast(0)

                    if (okCount < batchCount) {
                        val bad = statuses.getOrNull(okCount) ?: -1
                        if (bad == 7) break // NO_APP (user exited vox)
                        quiet = 16
                        while (sendAckChannel.tryReceive().isSuccess) {}
                        delay(25)
                    }
                }
            }
            sendAppPacket(slot, "V1D".toByteArray(Charsets.UTF_8))
            val dt = (System.currentTimeMillis() - t0) / 1000.0
            val audioS = ttsBlocks.size * 0.03
            BridgeBus.log("Speaker stream done in ${String.format(Locale.US, "%.1fs (%.2fx real-time)", dt, audioS / dt.coerceAtLeast(0.05))}.")
        } finally {
            gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
        }
    }

    private suspend fun updateWatchAppFromTailscale() {
        val base = (prefs().getString("tailscale_url", "") ?: "").trim().trimEnd('/')
        if (base.isEmpty()) {
            BridgeBus.log("Enter your Home PC Tailscale URL first.")
            return
        }
        BridgeBus.log("Downloading latest vox.wp2app from $base/download/vox.wp2app ...")
        val pkgBytes = try {
            val c = okhttp3.OkHttpClient()
            val req = okhttp3.Request.Builder().url("$base/download/vox.wp2app").get().build()
            c.newCall(req).execute().use { r ->
                if (!r.isSuccessful) error("HTTP ${r.code}")
                r.body?.bytes() ?: error("Empty body")
            }
        } catch (e: Exception) {
            BridgeBus.log("Failed to fetch vox.wp2app: ${e.message}")
            return
        }

        // Find 'vox' slot (or first free slot)
        var targetSlot = 1
        var firstFree = -1
        for (s in 0..15) {
            val info = stubRequest(STUB_INFO, byteArrayOf(s.toByte()), timeoutMs = 2000) ?: continue
            if (info.isEmpty() || info[0].toInt() != 0) continue
            if (info.size == 1) {
                if (firstFree < 0) firstFree = s
            } else if (info.size >= 65) {
                val rawName = info.copyOfRange(9, 33)
                val nul = rawName.indexOf(0)
                val name = String(if (nul >= 0) rawName.copyOf(nul) else rawName, Charsets.UTF_8)
                if (name == "vox") {
                    targetSlot = s
                    break
                }
            }
        }
        if (targetSlot < 0 && firstFree >= 0) targetSlot = firstFree

        val crc = java.util.zip.CRC32().apply { update(pkgBytes) }.value.toInt()
        val beginPayload = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
            .put(targetSlot.toByte()).putInt(pkgBytes.size).putInt(crc).array()

        gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        BridgeBus.log("Installing vox.wp2app (${pkgBytes.size} B) to Watch Slot $targetSlot (close vox on watch first!)...")
        val bRep = stubRequest(STUB_BEGIN, beginPayload, timeoutMs = 6000)
        if (bRep == null || bRep.isEmpty() || bRep[0].toInt() != 0) {
            val code = bRep?.firstOrNull()?.toInt() ?: -1
            BridgeBus.log("Watch refused install (code=$code; if 5=BUSY, press Crown on watch to exit vox first!).")
            return
        }

        val totalChunks = (pkgBytes.size + 127) / 128
        var offset = 0
        var idx = 0
        while (offset < pkgBytes.size) {
            val end = (offset + 128).coerceAtMost(pkgBytes.size)
            val part = pkgBytes.copyOfRange(offset, end)
            val dPayload = ByteBuffer.allocate(4 + part.size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(offset).put(part).array()
            val dRep = stubRequest(STUB_DATA, dPayload, timeoutMs = 5000)
            if (dRep == null || dRep.isEmpty() || dRep[0].toInt() != 0) {
                BridgeBus.log("Chunk failed at offset $offset (status=${dRep?.firstOrNull()})")
                return
            }
            offset = end
            idx++
            if (idx % 100 == 0 || idx == totalChunks) {
                BridgeBus.log("Watch install progress: ${(offset * 100) / pkgBytes.size}% ($idx/$totalChunks)")
            }
        }

        val eRep = stubRequest(STUB_END, byteArrayOf(0), timeoutMs = 6000)
        if (eRep != null && eRep.isNotEmpty() && eRep[0].toInt() == 0) {
            BridgeBus.log("SUCCESS! Updated vox.wp2app on Watch Slot $targetSlot over Phone BLE!")
        } else {
            BridgeBus.log("STUB_END failed: ${eRep?.firstOrNull()}")
        }
    }

    private suspend fun sendAppPacket(slot: Int, appPayload: ByteArray): Boolean {
        val body = ByteArray(1 + appPayload.size)
        body[0] = (slot and 0xFF).toByte()
        System.arraycopy(appPayload, 0, body, 1, appPayload.size)
        repeat(8) {
            val rep = stubRequest(CmfCrypto.STUB_SEND, body, timeoutMs = 1500)
            val status = rep?.firstOrNull()?.toInt() ?: -1
            if (status == 0) return true
            if (status == 8 || status == 9) {
                delay(35) // Watch inbox temporarily full or paused
            } else {
                return false
            }
        }
        return false
    }

    private suspend fun stubRequest(c2: Int, payload: ByteArray, timeoutMs: Long): ByteArray? = sendMutex.withLock {
        val g = gatt ?: return null
        val ch = cmdWriteChar ?: return null
        val key = channelKey ?: return null
        val def = CompletableDeferred<ByteArray>()
        pendingAckC2 = c2 or 0xA000
        pendingAckDef = def
        val raw = CmfCrypto.buildFrame(CmfCrypto.SYSTEM, c2, payload, key)
        writeRaw(g, ch, raw)
        val res = withTimeoutOrNull(timeoutMs) { def.await() }
        pendingAckC2 = 0
        pendingAckDef = null
        return res
    }

    private fun writeRaw(g: BluetoothGatt, ch: BluetoothGattCharacteristic, bytes: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
        } else {
            @Suppress("DEPRECATION")
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            @Suppress("DEPRECATION")
            ch.value = bytes
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
    }

    private fun utf8Clip(s: String, maxBytes: Int): ByteArray {
        val raw = s.toByteArray(Charsets.UTF_8)
        if (raw.size <= maxBytes) return raw
        var n = maxBytes
        while (n > 0 && (raw[n].toInt() and 0xC0) == 0x80) n--
        return raw.copyOf(n)
    }

    private fun utf8Chunks(s: String, maxChunk: Int): List<ByteArray> {
        if (s.isEmpty()) return listOf(" ".toByteArray())
        val raw = s.toByteArray(Charsets.UTF_8)
        val out = mutableListOf<ByteArray>()
        var i = 0
        while (i < raw.size) {
            var end = (i + maxChunk).coerceAtMost(raw.size)
            while (end < raw.size && (raw[end].toInt() and 0xC0) == 0x80) end--
            if (end <= i) end = (i + maxChunk).coerceAtMost(raw.size)
            out.add(raw.copyOfRange(i, end))
            i = end
        }
        return out
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel("vox_ble", "CMF Vox Watch Bridge", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, "vox_ble")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("CMF Vox Bridge")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(101, buildNotification(text))
    }
}
