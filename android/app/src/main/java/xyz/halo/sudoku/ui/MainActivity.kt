package xyz.halo.sudoku.ui


import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.halo.sudoku.R
import xyz.halo.sudoku.ble.GlassesState
import xyz.halo.sudoku.service.Puzzle
import xyz.halo.sudoku.service.Session
import xyz.halo.sudoku.service.Status
import xyz.halo.sudoku.service.SudokuService
import xyz.halo.sudoku.solver.Sudoku

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Session.init(this)
        xyz.halo.sudoku.service.Modes.init(this)
        xyz.halo.sudoku.service.PokerSession.init(this)
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            Session.debugDir = java.io.File(filesDir, "debug")
        }
        if (savedInstanceState == null) handle(intent)
        setContent { SudokuTheme { Screen() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    /** A photo shared into the app, or (debug builds) a file path for testing on an emulator. */
    private fun handle(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableExtra(Intent.EXTRA_STREAM)
            uri?.let { decode(this, it) }?.let(Session::fromBitmap)
        }
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            intent?.getStringExtra("debug_image")?.let { path ->
                val bmp = BitmapFactory.decodeFile(path)
                when {
                    bmp == null -> Session.note("debug_image: can't open $path")
                    xyz.halo.sudoku.service.Modes.mode.value == xyz.halo.sudoku.service.Mode.Poker -> xyz.halo.sudoku.service.PokerSession.fromPhoto(bmp)
                    else -> Session.fromBitmap(bmp)
                }
            }
        }
    }
}

private val Given = Color(0xFF1C1C1E)
private val Solved = Color(0xFF30A14E)
private val Unclear = Color(0xFFFF9F0A)
private val Clash = Color(0xFFFF453A)
private val Edited = Color(0xFF0A84FF)

private fun decode(context: Context, uri: Uri): Bitmap? = runCatching {
    // ImageDecoder applies the photo's EXIF rotation; software memory so its pixels can be read.
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        Session.note("opening ${info.mimeType} ${info.size.width}x${info.size.height}")
    }
}.recoverCatching {
    // Some providers' streams ImageDecoder can't seek in: fall back to BitmapFactory.
    Session.note("ImageDecoder failed (${it.javaClass.simpleName}: ${it.message}), trying BitmapFactory")
    context.contentResolver.openInputStream(uri).use { s -> BitmapFactory.decodeStream(s) } ?: error("BitmapFactory couldn't read it either")
}.onFailure {
    Session.couldNotOpen("${it.javaClass.simpleName}: ${it.message}")
}.getOrNull()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Screen() {
    val context = LocalContext.current
    val glasses by Session.glasses.collectAsStateWithLifecycle()
    val status by Session.status.collectAsStateWithLifecycle()
    val puzzle by Session.puzzle.collectAsStateWithLifecycle()
    val log by Session.log.collectAsStateWithLifecycle()
    val mode by xyz.halo.sudoku.service.Modes.mode.collectAsStateWithLifecycle()
    var selected by remember { mutableStateOf<Int?>(null) }
    var showLog by rememberSaveable { mutableStateOf(false) }

    var missing by remember { mutableStateOf(missingPermissions(context)) }
    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        missing = missingPermissions(context)
        SudokuService.start(context, SudokuService.ACTION_GLASSES_ON)
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) Session.note("photo picker: nothing chosen")
        else {
            Session.note("photo picker: got ${uri.authority}")
            decode(context, uri)?.let {
                selected = null
                if (mode == xyz.halo.sudoku.service.Mode.Poker) xyz.halo.sudoku.service.PokerSession.fromPhoto(it) else Session.fromBitmap(it)
            }
        }
    }
    LaunchedEffect(Unit) { SudokuService.start(context) }

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) }) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding() + 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (missing.isNotEmpty()) item {
                Section("Permissions") {
                    Text("Bluetooth reaches the glasses; notifications keep the connection running in the background.")
                    Button(onClick = { askPermissions.launch(missing.toTypedArray()) }) { Text("Grant") }
                }
            }
            item {
                // Which game the glasses help with.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (m in xyz.halo.sudoku.service.Mode.entries) {
                        if (m == mode) Button(onClick = {}) { Text(m.name) }
                        else OutlinedButton(onClick = { xyz.halo.sudoku.service.Modes.set(m) }) { Text(m.name) }
                    }
                }
            }
            if (mode == xyz.halo.sudoku.service.Mode.Poker) {
                item {
                    Section("Glasses") {
                        Text(glassesText(glasses), color = if (glasses == GlassesState.Ready) Solved else Color.Unspecified)
                        if (glasses == GlassesState.Off) OutlinedButton(onClick = { SudokuService.start(context, SudokuService.ACTION_GLASSES_ON) }) {
                            Text("Connect")
                        }
                    }
                }
                item { PokerScreen(onScan = { pick.launch("image/*") }) }
            }
            if (mode == xyz.halo.sudoku.service.Mode.Sudoku) item {
                Section("Glasses") {
                    Text(glassesText(glasses), color = if (glasses == GlassesState.Ready) Solved else Color.Unspecified)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = glasses == GlassesState.Ready, onClick = { selected = null; Session.capture() }) {
                            Text("Take photo")
                        }
                        if (glasses == GlassesState.Off) OutlinedButton(onClick = { SudokuService.start(context, SudokuService.ACTION_GLASSES_ON) }) {
                            Text("Connect")
                        }
                        OutlinedButton(onClick = { pick.launch("image/*") }) { Text("Use a photo") }
                    }
                    Text("On the glasses: press = photo, double press = show the answer again, hold = clear.",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            if (mode == xyz.halo.sudoku.service.Mode.Sudoku) item { StatusLine(status) }
            if (mode == xyz.halo.sudoku.service.Mode.Sudoku) puzzle?.let { p ->
                p.photo?.let { item { PhotoCard(p) } }
                item { GridCard(p, selected) { selected = if (selected == it) null else it } }
                selected?.let { i ->
                    item {
                        NumberPad(onDigit = { d -> Session.setCell(i, d); selected = null })
                    }
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { selected = null; Session.clear() }) { Text("Clear") }
                    }
                }
            }
            item {
                TextButton(onClick = { showLog = !showLog }) { Text(if (showLog) "Hide log" else "Show log") }
                if (showLog) Text(log.joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        }
    }
}

private fun glassesText(s: GlassesState) = when (s) {
    GlassesState.Off -> "Not connected"
    GlassesState.Scanning -> "Looking for Halo glasses..."
    GlassesState.Connecting -> "Connecting..."
    GlassesState.Pairing -> "Pairing: accept the prompt on your phone"
    GlassesState.Starting -> "Starting the sudoku app on the glasses..."
    GlassesState.Ready -> "Connected: press the glasses' button to photograph a sudoku"
    GlassesState.Reconnecting -> "Reconnecting..."
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun StatusLine(s: Status) {
    when (s) {
        Status.Idle -> Text("Take a photo with the glasses, or use one from the phone.")
        is Status.Receiving -> Column {
            Text("Receiving photo from the glasses: ${s.bytes / 1024} KB")
            LinearProgressIndicator(progress = { (s.bytes / 50_000f).coerceAtMost(1f) }, Modifier.fillMaxWidth())
        }
        is Status.Working -> Column { Text(s.what); LinearProgressIndicator(Modifier.fillMaxWidth()) }
        is Status.Done -> Text(s.message, color = if (s.sure) Solved else Unclear, fontWeight = FontWeight.SemiBold)
        is Status.Failed -> Text(s.message, color = Clash)
    }
}

/** The photo with the grid it found outlined. */
@Composable
private fun PhotoCard(p: Puzzle) {
    val bmp = p.photo ?: return
    val image = remember(bmp) { bmp.asImageBitmap() }
    Card(Modifier.fillMaxWidth()) {
        Canvas(Modifier.fillMaxWidth().aspectRatio(bmp.width.toFloat() / bmp.height)) {
            drawImage(image, srcOffset = IntOffset.Zero, srcSize = IntSize(bmp.width, bmp.height),
                dstSize = IntSize(size.width.toInt(), size.height.toInt()))
            val c = p.corners ?: return@Canvas
            val f = size.width / bmp.width
            val path = Path().apply {
                moveTo(c[0].x.toFloat() * f, c[0].y.toFloat() * f)
                for (k in 1..3) lineTo(c[k].x.toFloat() * f, c[k].y.toFloat() * f)
                close()
            }
            drawPath(path, Solved, style = Stroke(width = 3.dp.toPx()))
            c.forEach { drawCircle(Solved, 5.dp.toPx(), Offset(it.x.toFloat() * f, it.y.toFloat() * f)) }
        }
    }
}

@Composable
private fun GridCard(p: Puzzle, selected: Int?, select: (Int) -> Unit) {
    val solution = (p.result as? Sudoku.Result.Solved)?.grid
    val clashes = (p.result as? Sudoku.Result.Conflict)?.cells ?: emptySet()
    val line = MaterialTheme.colorScheme.onSurface
    Card(Modifier.fillMaxWidth()) {
        Box(Modifier.padding(12.dp).fillMaxWidth().aspectRatio(1f).background(Color.White)) {
            Column(Modifier.fillMaxSize()) {
                for (r in 0 until 9) Row(Modifier.weight(1f)) {
                    for (c in 0 until 9) {
                        val i = r * 9 + c
                        val given = p.givens[i]
                        val bg = when {
                            i == selected -> Edited.copy(alpha = 0.25f)
                            i in p.unread -> Unclear.copy(alpha = 0.45f)
                            i in clashes -> Clash.copy(alpha = 0.35f)
                            else -> Color.Transparent
                        }
                        Box(Modifier.weight(1f).fillMaxSize().background(bg).border(0.5.dp, Color(0xFFC7C7CC)).clickable { select(i) },
                            contentAlignment = Alignment.Center) {
                            val (text, color, weight) = when {
                                given != 0 -> Triple("$given", if (i in p.edited) Edited else Given, FontWeight.Bold)
                                i in p.unread -> Triple("?", Unclear, FontWeight.Bold)
                                solution != null -> Triple("${solution[i]}", Solved, FontWeight.Normal)
                                else -> Triple("", Given, FontWeight.Normal)
                            }
                            Text(text, color = color, fontWeight = weight, fontSize = 20.sp)
                        }
                    }
                }
            }
            // Thick lines around the 3×3 boxes.
            Canvas(Modifier.fillMaxSize()) {
                val s = size.width / 3
                for (k in 0..3) {
                    drawLine(Given, Offset(k * s, 0f), Offset(k * s, size.height), 2.5.dp.toPx())
                    drawLine(Given, Offset(0f, k * s), Offset(size.width, k * s), 2.5.dp.toPx())
                }
            }
        }
        Text("Tap a cell to correct it. Bold = read from the photo, green = answer, blue = your fix.",
            Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp), style = MaterialTheme.typography.bodySmall,
            color = line.copy(alpha = 0.7f))
    }
}

@Composable
private fun NumberPad(onDigit: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (d in 1..9) OutlinedButton(onClick = { onDigit(d) }, Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) { Text("$d") }
        OutlinedButton(onClick = { onDigit(0) }, Modifier.weight(1.3f), contentPadding = PaddingValues(0.dp)) { Text("✕") }
    }
}

private fun missingPermissions(context: Context): List<String> {
    val wanted = buildList {
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
    }
    return wanted.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
}

@Composable
private fun SudokuTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
