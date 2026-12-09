package xyz.halo.sudoku.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import kotlin.math.min
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

enum class GlassesState { Off, Scanning, Connecting, Pairing, Starting, Ready, Reconnecting }

/**
 * Bluetooth link to Halo glasses. Finds them, bonds, uploads
 * sudoku.lua (with brilliant-msg's data.lua) and keeps the connection up.
 * Callers draw with [show], collect buttons from [events] and camera images from [photos].
 *
 * Once the app runs, everything sent is a brilliant-msg message: split into
 * packets the way brilliant_ble does it, written without response, and paced
 * by data.lua's per-packet ACKs so Halo's 4 KB receive queue never overflows.
 *
 * Android's GATT allows one operation at a time, so every operation goes
 * through [op], which waits for its callback before the next one starts.
 */
@SuppressLint("MissingPermission") // callers check BLUETOOTH_SCAN/CONNECT first
class HaloLink(
    private val context: Context,
    private val scope: CoroutineScope,
    /** Files to upload, in order (name to contents); the last one is the app that gets required. */
    private val luaFiles: List<Pair<String, String>>,
    private val rememberDevice: (String?) -> Unit,
    private val log: (String) -> Unit = {},
) {
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter

    private val _state = MutableStateFlow(GlassesState.Off)
    val state: StateFlow<GlassesState> = _state.asStateFlow()
    private val _events = MutableSharedFlow<SudokuProtocol.Event>(extraBufferCapacity = 64)
    val events: SharedFlow<SudokuProtocol.Event> = _events.asSharedFlow()
    val isReady get() = _state.value == GlassesState.Ready

    /** Complete JPEGs from the glasses' camera. */
    private val _photos = MutableSharedFlow<ByteArray>(extraBufferCapacity = 2)
    val photos: SharedFlow<ByteArray> = _photos.asSharedFlow()
    /** Bytes of the photo being received, or null when none is coming in. */
    private val _photoBytes = MutableStateFlow<Int?>(null)
    val photoBytes: StateFlow<Int?> = _photoBytes.asStateFlow()
    private val photo = java.io.ByteArrayOutputStream()

    private var gatt: BluetoothGatt? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var mtu = 23
    private var address: String? = null
    private var wanted = false
    private var session: Job? = null
    private var backoffMs = 2_000L

    private val opLock = Mutex()
    private var pendingOp: CompletableDeferred<Int>? = null // resolves with a GATT status
    private var pendingPrint: CompletableDeferred<String>? = null
    private var ready = CompletableDeferred<Unit>()

    val isSupported get() = adapter != null

    // ---------- display ----------

    /** Only the newest screen matters: one being sent finishes, then the latest one goes. */
    private var outbox = Channel<String>(Channel.CONFLATED)
    private var sender: Job? = null
    private val unacked = AtomicInteger(0)
    @Volatile private var ackFailed = false

    /** Sends a text command (see nerd_neck.lua). Dropped if not connected. */
    fun show(command: String) {
        if (_state.value == GlassesState.Ready) outbox.trySend(command)
    }

    private suspend fun sendLoop(box: Channel<String>) {
        for (command in box) {
            runCatching { message(BrilliantMsg.MSG_TEXT, command.toByteArray()); settle() }
                .onFailure { log("display write failed: ${it.message}") }
        }
    }

    /** One brilliant-msg message, never more packets in flight than Halo's queue holds. */
    private suspend fun message(code: Int, payload: ByteArray) {
        val size = BrilliantMsg.packetSize(mtu)
        val window = BrilliantMsg.window(size)
        for (packet in BrilliantMsg.packets(code, payload, size)) {
            waitForAcks(window - 1)
            unacked.incrementAndGet()
            try {
                write(packet, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
            } catch (e: Exception) {
                unacked.decrementAndGet()
                throw e
            }
        }
    }

    /** Waits until every packet is acknowledged, and fails if the glasses reported an error. */
    private suspend fun settle() {
        waitForAcks(0)
        if (ackFailed) {
            ackFailed = false
            error("the glasses couldn't process a message")
        }
    }

    private suspend fun waitForAcks(atMost: Int) {
        withTimeout(3_000) { while (unacked.get() > atMost) delay(4) }
    }

    /** Connect to the remembered glasses, or scan for any Halo if none. */
    fun start(savedAddress: String?) {
        wanted = true
        address = savedAddress
        if (savedAddress != null) connect(savedAddress) else scan()
    }

    fun stop() {
        wanted = false
        session?.cancel()
        stopScan()
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        _state.value = GlassesState.Off
    }

    /** Forget the remembered glasses and look for new ones. */
    fun forget() {
        stop()
        rememberDevice(null)
    }

    // ---------- scanning ----------

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            stopScan()
            log("found ${result.device.name ?: result.device.address}")
            address = result.device.address
            rememberDevice(result.device.address)
            connect(result.device.address)
        }

        override fun onScanFailed(errorCode: Int) {
            log("scan failed ($errorCode)")
            retryLater()
        }
    }

    private fun scan() {
        val scanner = adapter?.bluetoothLeScanner ?: return retryLater()
        _state.value = GlassesState.Scanning
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SudokuProtocol.SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, scanCallback)
        scope.launch {
            delay(30_000)
            if (_state.value == GlassesState.Scanning) {
                stopScan()
                retryLater()
            }
        }
    }

    private fun stopScan() {
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
    }

    // ---------- connection ----------

    private fun connect(addr: String) {
        val device = runCatching { adapter?.getRemoteDevice(addr) }.getOrNull() ?: return scan()
        _state.value = GlassesState.Connecting
        ready = CompletableDeferred()
        gatt?.close()
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun retryLater() {
        if (!wanted) return
        _state.value = GlassesState.Reconnecting
        val wait = backoffMs
        backoffMs = min(backoffMs * 2, 60_000L)
        scope.launch {
            delay(wait)
            if (wanted) address?.let { connect(it) } ?: scan()
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                session?.cancel()
                session = scope.launch { setUp(g) }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("disconnected (status $status)")
                session?.cancel()
                sender?.cancel()
                outbox.close()
                unacked.set(0)
                tx = null
                pendingOp?.complete(-1)
                pendingPrint?.cancel()
                g.close()
                if (gatt === g) gatt = null
                retryLater()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
            pendingOp?.complete(status)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            pendingOp?.complete(status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            pendingOp?.complete(status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            pendingOp?.complete(status)
        }

        @Deprecated("Used below API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) received(c.value ?: return)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            received(value)
        }
    }

    private fun received(value: ByteArray) {
        if (value.isEmpty()) return
        BrilliantMsg.ackStatus(value)?.let { status ->
            if (status != 0) ackFailed = true
            if (unacked.get() > 0) unacked.decrementAndGet()
            return
        }
        if (value[0] == SudokuProtocol.DATA && value.size >= 2 && value[1] == SudokuProtocol.IMAGE_CHUNK) {
            photo.write(value, 2, value.size - 2)
            _photoBytes.value = photo.size()
            return
        }
        if (value[0] == SudokuProtocol.DATA && value.size == 2 && value[1] == SudokuProtocol.IMAGE_END) {
            val jpeg = photo.toByteArray()
            photo.reset()
            _photoBytes.value = null
            log("photo received: ${jpeg.size / 1024} KB")
            _photos.tryEmit(jpeg)
            return
        }
        if (value[0] == SudokuProtocol.DATA) {
            if (value.size >= 2 && value[1] == 'P'.code.toByte()) { photo.reset(); _photoBytes.value = 0 }
            val event = SudokuProtocol.parseEvent(value.copyOfRange(1, value.size)) ?: return
            if (event == SudokuProtocol.Event.Ready) ready.complete(Unit)
            if (event is SudokuProtocol.Event.Error) log("glasses script error: ${event.message}")
            _events.tryEmit(event)
        } else {
            pendingPrint?.complete(String(value, Charsets.UTF_8))
        }
    }

    private suspend fun setUp(g: BluetoothGatt) {
        try {
            val device = g.device
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                // Halo only talks to bonded hosts. Android shows its pairing prompt.
                _state.value = GlassesState.Pairing
                awaitBond(device)
            }
            _state.value = GlassesState.Starting
            op { g.requestMtu(512) }
            check(op { g.discoverServices() } == BluetoothGatt.GATT_SUCCESS) { "service discovery failed" }
            val service = g.getService(SudokuProtocol.SERVICE) ?: error("these aren't Halo glasses")
            val rx = service.getCharacteristic(SudokuProtocol.RX) ?: error("RX characteristic missing")
            tx = service.getCharacteristic(SudokuProtocol.TX) ?: error("TX characteristic missing")
            g.setCharacteristicNotification(rx, true)
            val cccd = rx.getDescriptor(SudokuProtocol.CCCD) ?: error("RX can't notify")
            check(writeDescriptor(g, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothGatt.GATT_SUCCESS) {
                "couldn't subscribe to the glasses"
            }

            write(byteArrayOf(SudokuProtocol.BREAK)) // stop anything already running
            delay(250)
            val maxLua = min(mtu, 512) - 3
            for ((name, content) in luaFiles) {
                for (line in SudokuProtocol.uploadLines(name, content, maxLua)) {
                    val reply = lua(line)
                    check(reply.trim() == "1") { "upload of $name failed: $reply" }
                }
            }
            unacked.set(0)
            ackFailed = false
            outbox.close()
            outbox = Channel(Channel.CONFLATED)
            val app = luaFiles.last().first.removeSuffix(".lua")
            write("require('$app')".toByteArray()) // runs forever: no print to wait for
            withTimeout(5_000) { ready.await() }
            val box = outbox
            sender?.cancel()
            sender = scope.launch { sendLoop(box) }
            backoffMs = 2_000L
            _state.value = GlassesState.Ready
            log("glasses ready (MTU $mtu)")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log("glasses setup failed: ${e.message}")
            g.disconnect()
        }
    }

    private suspend fun awaitBond(device: BluetoothDevice) {
        val bonded = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val d: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                if (d?.address != device.address) return
                when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)) {
                    BluetoothDevice.BOND_BONDED -> bonded.complete(true)
                    BluetoothDevice.BOND_NONE -> bonded.complete(false)
                }
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED)
        try {
            if (device.bondState != BluetoothDevice.BOND_BONDING) device.createBond()
            val ok = withTimeoutOrNull(60_000) { bonded.await() } ?: false
            check(ok) { "pairing with the glasses was declined or timed out (hold the button 5 s to open their pairing window)" }
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    /** Runs one GATT operation and waits for its callback. */
    private suspend fun op(start: () -> Boolean): Int = opLock.withLock {
        val done = CompletableDeferred<Int>()
        pendingOp = done
        check(start()) { "GATT operation couldn't start" }
        withTimeout(10_000) { done.await() }.also { pendingOp = null }
    }

    private suspend fun write(bytes: ByteArray, type: Int = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) {
        val g = gatt ?: error("not connected")
        val c = tx ?: error("not connected")
        val status = op {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, bytes, type) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run { c.writeType = type; c.value = bytes; g.writeCharacteristic(c) }
            }
        }
        check(status == BluetoothGatt.GATT_SUCCESS) { "write failed ($status)" }
    }

    private suspend fun writeDescriptor(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Int = op {
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run { d.value = value; g.writeDescriptor(d) }
        }
    }

    /** Sends one Lua line and waits for what it prints. */
    private suspend fun lua(line: String): String {
        val printed = CompletableDeferred<String>()
        pendingPrint = printed
        write(line.toByteArray(Charsets.UTF_8))
        return withTimeout(5_000) { printed.await() }.also { pendingPrint = null }
    }
}
