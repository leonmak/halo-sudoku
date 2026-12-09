package xyz.halo.sudoku.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import xyz.halo.sudoku.R
import xyz.halo.sudoku.ble.GlassesState
import xyz.halo.sudoku.ble.HaloLink
import xyz.halo.sudoku.ble.SudokuProtocol
import xyz.halo.sudoku.ble.SudokuProtocol.Event as E
import xyz.halo.sudoku.ui.MainActivity

/**
 * Keeps the glasses connected (pairing, Lua upload and messaging in
 * HaloLink), so a button press on the glasses works with the phone in your pocket.
 */
class SudokuService : LifecycleService() {
    private lateinit var halo: HaloLink

    override fun onCreate() {
        super.onCreate()
        Session.init(this)
        Modes.init(this)
        PokerSession.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_SERVICE, getString(R.string.channel_service), NotificationManager.IMPORTANCE_MIN))
        goForeground()
        val prefs = getSharedPreferences("sudoku", MODE_PRIVATE)
        fun asset(path: String) = assets.open(path).bufferedReader().readText()
        halo = HaloLink(this, lifecycleScope,
            listOf("data.lua" to asset("bmsg/data.lua"), "sudoku.lua" to asset("sudoku.lua")),
            rememberDevice = { prefs.edit().putString("glasses", it).apply() }, log = Session::note)
        Session.link = halo
        lifecycleScope.launch { halo.state.collect { Session._glasses.value = it; if (it == GlassesState.Ready) onReady() } }
        lifecycleScope.launch { halo.events.collect(::onEvent) }
        lifecycleScope.launch { halo.photoBytes.collect(Session::receiving) }
        lifecycleScope.launch {
            halo.photos.collect { jpeg ->
                if (Modes.mode.value == Mode.Sudoku) Session.fromJpeg(jpeg)
                else android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.let(PokerSession::fromPhoto)
            }
        }
        if (hasBluetoothPermission(this)) halo.start(prefs.getString("glasses", null))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_GLASSES_ON -> if (hasBluetoothPermission(this) && halo.state.value == GlassesState.Off) {
                halo.start(getSharedPreferences("sudoku", MODE_PRIVATE).getString("glasses", null))
            }
            ACTION_FORGET -> { halo.forget(); if (hasBluetoothPermission(this)) halo.start(null) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        Session.link = null
        halo.stop()
        Session._glasses.value = GlassesState.Off
        super.onDestroy()
    }

    private fun onReady() {
        if (Modes.mode.value == Mode.Poker) PokerSession.showOnGlasses()
        else halo.show(SudokuProtocol.message(SudokuProtocol.COLOR_INFO, "Sudoku ready", "press to take a photo", 4))
    }

    private fun onEvent(e: E) {
        if (Modes.mode.value == Mode.Poker) {
            // A press photographs the cards (read when the photo arrives); double press shows the odds again; hold starts a new hand.
            when (e) {
                E.Capturing -> Session.receiving(0)
                E.DoublePress -> PokerSession.showOnGlasses()
                E.LongPress -> PokerSession.newHand()
                is E.Error -> Session.note("glasses: ${e.message}")
                E.Ready -> Unit
            }
            return
        }
        when (e) {
            E.Capturing -> Session.receiving(0)
            E.LongPress -> Session.clear()
            E.DoublePress -> Session.puzzle.value?.let { p ->
                (p.result as? xyz.halo.sudoku.solver.Sudoku.Result.Solved)?.let { halo.show(SudokuProtocol.grid(p.givens, it.grid)) }
            }
            is E.Error -> Session.note("glasses: ${e.message}")
            E.Ready -> Unit
        }
    }

    private fun goForeground() {
        val n = NotificationCompat.Builder(this, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_dot)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.service_text))
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
        val type = if (hasBluetoothPermission(this)) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        ServiceCompat.startForeground(this, 1, n, type)
    }

    companion object {
        const val ACTION_GLASSES_ON = "glasses_on"
        const val ACTION_FORGET = "forget"
        private const val CH_SERVICE = "service"

        fun hasBluetoothPermission(c: Context): Boolean {
            val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                listOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            return perms.all { ContextCompat.checkSelfPermission(c, it) == PackageManager.PERMISSION_GRANTED }
        }

        fun start(c: Context, action: String? = null) {
            ContextCompat.startForegroundService(c, Intent(c, SudokuService::class.java).setAction(action))
        }
    }
}
