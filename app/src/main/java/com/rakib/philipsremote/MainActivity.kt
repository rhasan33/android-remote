package com.rakib.philipsremote

import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.material.icons.filled.Tv
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Input
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Bg = Color(0xFF121417)
private val Key = Color(0xFF23272E)
private val Accent = Color(0xFF1F6FEB)
private val PowerRed = Color(0xFFD9363E)

class MainActivity : ComponentActivity() {

    private lateinit var store: TvStore
    private var status by mutableStateOf("")
    private var screen by mutableStateOf(Screen.Remote)

    enum class Screen { Remote, Setup }

    private fun client() = PhilipsTvClient(store.host, store.user, store.password)
    private var cachedClient: PhilipsTvClient? = null
    private fun tv(): PhilipsTvClient {
        val c = cachedClient
        if (c != null && c.host == store.host && c.user == store.user && c.password == store.password) return c
        return client().also { cachedClient = it }
    }

    private fun atv(): AtvRemote = RemoteHolder.get(applicationContext, store.host)

    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    override fun onStart() {
        super.onStart()
        // Keep one live connection while the app is in front; reconnect when the Wi-Fi changes.
        if (store.isAtv && store.isPaired) atv().keepAlive = true
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                if (store.isAtv && store.isPaired) RemoteHolder.current()?.reconnectNow()
            }
        }
        runCatching {
            cm.registerNetworkCallback(
                android.net.NetworkRequest.Builder().addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI).build(), cb)
            networkCallback = cb
        }
    }

    override fun onStop() {
        super.onStop()
        networkCallback?.let { cb -> runCatching { getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        networkCallback = null
        // Let go of the TV while the app is in the background; it reconnects when the app comes back.
        RemoteHolder.current()?.let { r -> Thread { r.close() }.start() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = TvStore(this)
        if (!store.isPaired) screen = Screen.Setup
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Bg, surface = Bg)) {
                Surface(Modifier.fillMaxSize(), color = Bg) {
                    when (screen) {
                        Screen.Remote -> RemoteScreen()
                        Screen.Setup -> SetupScreen()
                    }
                }
            }
        }
    }

    /** Phone volume buttons control the TV volume while the remote is open. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (screen == Screen.Remote && store.isPaired) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> { send(Keys.VOLUME_UP); return true }
                KeyEvent.KEYCODE_VOLUME_DOWN -> { send(Keys.VOLUME_DOWN); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun tvDo(label: String? = null, block: suspend PhilipsTvClient.() -> Unit) {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { tv().block() }
                if (label != null) status = label
            } catch (e: Exception) {
                status = e.message ?: e.toString()
            }
        }
    }

    private fun send(key: String) {
        if (!store.isAtv) return tvDo { sendKey(key) }
        val code = AtvRemote.keyMap[key] ?: return
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { atv().sendKey(code) }
            } catch (e: Exception) {
                status = e.message ?: e.toString()
            }
        }
    }

    /**
     * Power: if the TV answers and is On, send Standby. Otherwise wake it with Wake-on-LAN
     * (if a MAC is saved) and ask for powerstate On.
     */
    private val wakeMacs get() = WakeOnLan.candidateMacs(store.mac, store.certMac)
    private var powerBusy = false

    /**
     * Android TV power: on -> POWER (off); light standby (still on the network) -> WAKEUP;
     * deep standby -> Wake-on-LAN bursts every 5 s, wait up to 40 s for the TV, then WAKEUP.
     */
    private fun togglePower() {
        if (store.isAtv) {
            if (powerBusy) return
            powerBusy = true
            lifecycleScope.launch {
                try {
                    status = withContext(Dispatchers.IO) { atvPower { msg -> lifecycleScope.launch { status = msg } } }
                } finally {
                    powerBusy = false
                }
            }
            return
        }
        lifecycleScope.launch {
            status = withContext(Dispatchers.IO) {
                val tv = tv()
                val state = runCatching { tv.getPowerState() }.getOrNull()
                if (state == "On") {
                    runCatching { tv.sendKey(Keys.STANDBY) }
                        .fold({ "Switching off" }, { it.message ?: "Error" })
                } else {
                    if (store.mac.isNotBlank()) runCatching { PhilipsTvClient.sendWakeOnLan(store.mac) }
                    runCatching { tv.setPowerState(true) }
                        .recoverCatching { tv.sendKey(Keys.STANDBY) }
                        .fold({ "Switching on" }, {
                            "TV not reachable. Enable 'Switch on with Wi-Fi' on the TV and save its MAC in Settings."
                        })
                }
            }
        }
    }

    private fun atvPower(progress: (String) -> Unit): String {
        val r = atv()
        // 1. TV on the network (on, or light standby)?
        try {
            r.ensureConnected()
            return if (r.isOn == false) {
                r.sendKey(AtvRemote.KEY_WAKEUP); "Turning the TV on"
            } else {
                r.sendKey(AtvRemote.KEY_POWER); "Turning the TV off"
            }
        } catch (_: Exception) {
        }
        // 2. Deep standby: wake it over Wi-Fi and wait for it.
        val macs = wakeMacs
        if (macs.isEmpty()) return "The TV is off and its MAC address is unknown. Add it under Settings > Advanced."
        progress("Waking the TV…")
        val start = System.currentTimeMillis()
        var lastWake = 0L
        while (System.currentTimeMillis() - start < 40_000) {
            if (System.currentTimeMillis() - lastWake > 5_000) {
                lastWake = System.currentTimeMillis()
                runCatching { WakeOnLan.send(applicationContext, macs, store.host) }
            }
            if (PhilipsTvClient.isPortOpen(store.host, 6466, 800)) {
                progress("TV is waking up…")
                try {
                    r.ensureConnected()
                    if (r.isOn != true) r.sendKey(AtvRemote.KEY_WAKEUP)
                    return "TV is on"
                } catch (_: Exception) {
                }
            }
            Thread.sleep(1500)
        }
        return "The TV didn't respond to the wake-up. On the TV, turn on Settings > Wireless and networks > " +
            "Wired or Wi-Fi > Switch on with Wi-Fi (WoWLAN)."
    }

    // ------------------------------------------------------------------ Remote screen

    @Composable
    private fun RemoteScreen() {
        Column(
            Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RoundKey(Icons.Default.PowerSettingsNew, "Power", color = PowerRed) { togglePower() }
                Spacer(Modifier.weight(1f))
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(store.name.ifBlank { "Philips TV" }, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    if (store.isAtv) ConnectionIndicator()
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { screen = Screen.Setup }) {
                    Icon(Icons.Default.Settings, "Settings", tint = Color.LightGray)
                }
            }
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth()) {
                RoundKey(Icons.Default.Input, "Input") { send(Keys.SOURCE) }
                RoundKey(Icons.Default.Home, "Home") { send(Keys.HOME) }
                RoundKey(Icons.Default.Menu, "Options") { send(Keys.OPTIONS) }
                if (!store.isAtv) AmbilightKey()
            }
            Spacer(Modifier.height(24.dp))
            DPad()
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth()) {
                RoundKey(Icons.AutoMirrored.Filled.ArrowBack, "Back") { send(Keys.BACK) }
                RoundKey(Icons.AutoMirrored.Filled.VolumeOff, "Mute") { send(Keys.MUTE) }
                RoundKey(Icons.Default.PlayArrow, "Play/Pause") { send(Keys.PLAY_PAUSE) }
            }
            Spacer(Modifier.height(24.dp))
            Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth()) {
                Rocker("VOL", { send(Keys.VOLUME_UP) }, { send(Keys.VOLUME_DOWN) })
                Rocker("CH", { send(Keys.CHANNEL_UP) }, { send(Keys.CHANNEL_DOWN) })
            }
            Spacer(Modifier.height(24.dp))
            NumberPad()
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ColorKey(Color(0xFFE53935)) { send(Keys.RED) }
                ColorKey(Color(0xFF43A047)) { send(Keys.GREEN) }
                ColorKey(Color(0xFFFDD835)) { send(Keys.YELLOW) }
                ColorKey(Color(0xFF1E88E5)) { send(Keys.BLUE) }
            }
            Spacer(Modifier.height(16.dp))
            Text(status, color = Color.Gray, fontSize = 13.sp)
        }
    }

    /** Small dot + text: connected, reconnecting, or TV off / not reachable. */
    @Composable
    private fun ConnectionIndicator() {
        val st by atv().state.collectAsState()
        val (color, text) = when (st) {
            AtvRemote.State.Connected -> Color(0xFF3FB950) to "Connected"
            AtvRemote.State.Connecting -> Color(0xFFD29922) to "Connecting…"
            AtvRemote.State.Disconnected -> Color(0xFF8B949E) to "TV off or not reachable"
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(color))
            Spacer(Modifier.width(6.dp))
            Text(text, color = Color.Gray, fontSize = 12.sp)
        }
    }

    @Composable
    private fun AmbilightKey() {
        var open by remember { mutableStateOf(false) }
        Box {
            RoundKey(Icons.Default.LightMode, "Ambilight", color = Color(0xFF6A4BC4)) { open = true }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                val item: @Composable (String, () -> Unit) -> Unit = { label, action ->
                    DropdownMenuItem(text = { Text(label) }, onClick = { open = false; action() })
                }
                item("Ambilight on") { tvDo("Ambilight on") { setAmbilightPower(true) } }
                item("Ambilight off") { tvDo("Ambilight off") { setAmbilightPower(false) } }
                item("Follow video: Standard") { tvDo("Ambilight: video") { setAmbilightStyle("FOLLOW_VIDEO", "STANDARD") } }
                item("Follow video: Vivid") { tvDo("Ambilight: vivid") { setAmbilightStyle("FOLLOW_VIDEO", "VIVID") } }
                item("Follow audio: Party") { tvDo("Ambilight: party") { setAmbilightStyle("FOLLOW_AUDIO", "PARTY") } }
                item("Colour: Warm white") { tvDo("Ambilight: warm white") { setAmbilightStyle("FOLLOW_COLOR", "ISF") } }
                item("Colour: Hot lava") { tvDo("Ambilight: hot lava") { setAmbilightStyle("FOLLOW_COLOR", "HOT_LAVA") } }
                item("Colour: Deep water") { tvDo("Ambilight: deep water") { setAmbilightStyle("FOLLOW_COLOR", "DEEP_WATER") } }
            }
        }
    }

    @Composable
    private fun DPad() {
        Box(Modifier.size(230.dp).clip(CircleShape).background(Key), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                ArrowKey(Icons.Default.KeyboardArrowUp) { send(Keys.UP) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ArrowKey(Icons.Default.KeyboardArrowLeft) { send(Keys.LEFT) }
                    val view = LocalView.current
                    Button(
                        onClick = { view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); send(Keys.OK) },
                        shape = CircleShape,
                        modifier = Modifier.size(84.dp),
                    ) { Text("OK", fontSize = 18.sp) }
                    ArrowKey(Icons.Default.KeyboardArrowRight) { send(Keys.RIGHT) }
                }
                ArrowKey(Icons.Default.KeyboardArrowDown) { send(Keys.DOWN) }
            }
        }
    }

    @Composable
    private fun ArrowKey(icon: ImageVector, onClick: () -> Unit) {
        val view = LocalView.current
        IconButton(
            onClick = { view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); onClick() },
            modifier = Modifier.size(64.dp),
        ) { Icon(icon, null, tint = Color.White, modifier = Modifier.size(40.dp)) }
    }

    @Composable
    private fun RoundKey(icon: ImageVector, label: String, color: Color = Key, size: Dp = 56.dp, onClick: () -> Unit) {
        val view = LocalView.current
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            IconButton(
                onClick = { view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); onClick() },
                modifier = Modifier.size(size).clip(CircleShape).background(color),
            ) { Icon(icon, label, tint = Color.White) }
            Text(label, color = Color.Gray, fontSize = 11.sp)
        }
    }

    @Composable
    private fun Rocker(label: String, up: () -> Unit, down: () -> Unit) {
        val view = LocalView.current
        Column(
            Modifier.width(80.dp).clip(RoundedCornerShape(40.dp)).background(Key).padding(vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            IconButton(onClick = { view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); up() }, Modifier.size(60.dp)) {
                Icon(Icons.Default.Add, "$label up", tint = Color.White)
            }
            Text(label, color = Color.LightGray, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            IconButton(onClick = { view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); down() }, Modifier.size(60.dp)) {
                Icon(Icons.Default.Remove, "$label down", tint = Color.White)
            }
        }
    }

    @Composable
    private fun NumberPad() {
        val rows = listOf(listOf(1, 2, 3), listOf(4, 5, 6), listOf(7, 8, 9), listOf(-1, 0, -2))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            rows.forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { n ->
                        when (n) {
                            -1 -> TextKey("INFO") { send(Keys.INFO) }
                            -2 -> TextKey("TV") { send(Keys.WATCH_TV) }
                            else -> TextKey(n.toString()) { send(Keys.digit(n)) }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun TextKey(text: String, onClick: () -> Unit) {
        val view = LocalView.current
        TextButton(
            onClick = { view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); onClick() },
            modifier = Modifier.size(width = 80.dp, height = 48.dp).clip(RoundedCornerShape(12.dp)).background(Key),
        ) { Text(text, color = Color.White, fontSize = 16.sp) }
    }

    @Composable
    private fun ColorKey(color: Color, onClick: () -> Unit) {
        TextButton(onClick = onClick, modifier = Modifier.size(width = 56.dp, height = 20.dp).clip(RoundedCornerShape(10.dp)).background(color)) {}
    }

    // ------------------------------------------------------------------ Setup screen

    private sealed interface Step {
        data object Searching : Step
        data class Found(val tvs: List<FoundTv>, val note: String? = null) : Step
        data class Requesting(val tv: FoundTv) : Step
        /** [finish] checks the code with the TV; [length] 4 digits (JointSpace) or 6 hex characters (Android TV). */
        data class EnterPin(val tv: FoundTv, val length: Int, val finish: suspend (String) -> Unit, val error: String? = null) : Step
        data class Checking(val tv: FoundTv) : Step
    }

    @Composable
    private fun SetupScreen() {
        var step by remember { mutableStateOf<Step>(Step.Searching) }
        var searchRun by remember { mutableStateOf(0) }
        var showAdvanced by remember { mutableStateOf(false) }
        var manualHost by remember { mutableStateOf(store.host) }
        var mac by remember { mutableStateOf(store.mac) }

        fun requestPin(tv: FoundTv) {
            step = Step.Requesting(tv)
            lifecycleScope.launch {
                step = try {
                    if (tv.atv) {
                        val p = AtvPairing(applicationContext, tv.host)
                        withContext(Dispatchers.IO) { p.start() }
                        Step.EnterPin(tv, 6, { code ->
                            withContext(Dispatchers.IO) { p.finish(code) }
                            store.protocol = "atv"; store.atvPaired = true
                            store.user = ""; store.password = ""
                        })
                    } else {
                        val c = PhilipsTvClient(tv.host)
                        val s = withContext(Dispatchers.IO) { c.startPairing() }
                        Step.EnterPin(tv, 4, { code ->
                            withContext(Dispatchers.IO) { c.finishPairing(s, code) }
                            store.protocol = "jointspace"; store.atvPaired = false
                            store.user = c.user; store.password = c.password
                            withContext(Dispatchers.IO) { c.getMac() }?.let { store.mac = it }
                        })
                    }
                } catch (e: Exception) {
                    Step.Found(listOf(tv), "Couldn't ask ${tv.name} for a code: ${e.message}")
                }
            }
        }

        fun submitPin(st: Step.EnterPin, pin: String) {
            step = Step.Checking(st.tv)
            lifecycleScope.launch {
                try {
                    if (mac.isNotBlank()) store.mac = mac
                    st.finish(pin)
                    store.host = st.tv.host; store.name = st.tv.name
                    if (st.tv.atv) AtvRemote.lastPairedMac?.let { store.certMac = it }
                    mac = store.mac
                    cachedClient = null
                    RemoteHolder.reset()
                    if (store.isAtv) atv().keepAlive = true
                    status = "Connected to ${st.tv.name}"
                    screen = Screen.Remote
                } catch (e: Exception) {
                    step = st.copy(error = (e.message ?: "That code didn't work.") + " Check the code on the TV, or tap 'Show a new code'.")
                }
            }
        }

        // Search automatically whenever this screen opens (and on "Search again").
        androidx.compose.runtime.LaunchedEffect(searchRun) {
            step = Step.Searching
            val tvs = TvFinder.scan(this@MainActivity)
            when {
                tvs == null -> step = Step.Found(emptyList(), "Your phone isn't on Wi-Fi. Connect to the same Wi-Fi as the TV.")
                tvs.size == 1 && !store.isPaired -> requestPin(tvs.first())
                else -> step = Step.Found(tvs)
            }
        }

        Column(
            Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Connect your TV", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f))
                if (store.isPaired) TextButton(onClick = { screen = Screen.Remote }) { Text("Done") }
            }
            if (store.isPaired) {
                Text("Connected to ${store.name.ifBlank { store.host }}", color = Color(0xFF7EE787), fontSize = 14.sp)
            }

            when (val st = step) {
                Step.Searching -> {
                    Spacer(Modifier.height(24.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        androidx.compose.material3.CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                        Text("Looking for your TV…", color = Color.White, fontSize = 18.sp)
                    }
                    Text("Make sure the TV is switched on and your phone is on the same Wi-Fi.", color = Color.Gray, fontSize = 14.sp)
                }

                is Step.Found -> {
                    st.note?.let { Text(it, color = Color(0xFFFFA657), fontSize = 14.sp) }
                    if (st.tvs.isEmpty()) {
                        Text("No TV found", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Check that the TV is on (not in standby) and on the same Wi-Fi as your phone. " +
                                "On the TV, Settings > Wireless and networks > Remote app control should be on.",
                            color = Color.Gray, fontSize = 14.sp,
                        )
                    } else {
                        Text(if (st.tvs.size == 1) "Found your TV. Tap it to connect." else "Tap your TV to connect.",
                            color = Color.Gray, fontSize = 14.sp)
                        st.tvs.forEach { tv -> TvCard(tv) { requestPin(tv) } }
                    }
                    OutlinedButton(onClick = { searchRun++ }) { Text("Search again") }
                }

                is Step.Requesting -> {
                    Spacer(Modifier.height(24.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        androidx.compose.material3.CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                        Text("Connecting to ${st.tv.name}…", color = Color.White, fontSize = 18.sp)
                    }
                }

                is Step.EnterPin -> PinEntry(st.tv, st.length, st.error, onSubmit = { submitPin(st, it) },
                    onResend = { requestPin(st.tv) }, onCancel = { step = Step.Found(listOf(st.tv)) })

                is Step.Checking -> {
                    Spacer(Modifier.height(24.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        androidx.compose.material3.CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                        Text("Checking the code…", color = Color.White, fontSize = 18.sp)
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            TextButton(onClick = { showAdvanced = !showAdvanced }) {
                Text(if (showAdvanced) "Hide advanced" else "Advanced", color = Color.Gray)
            }
            if (showAdvanced) {
                Text("Only needed if the TV isn't found automatically.", color = Color.Gray, fontSize = 13.sp)
                OutlinedTextField(
                    value = manualHost, onValueChange = { manualHost = it.trim() }, label = { Text("TV IP address") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(enabled = manualHost.isNotBlank(), onClick = {
                    val h = manualHost
                    lifecycleScope.launch {
                        val js = withContext(Dispatchers.IO) { PhilipsTvClient.isPortOpen(h, timeoutMs = 1500) }
                        val name = withContext(Dispatchers.IO) { AtvRemote.fetchName(h) } ?: "TV at $h"
                        requestPin(FoundTv(h, name, atv = !js))
                    }
                }) { Text("Connect to this address") }
                OutlinedTextField(
                    value = mac, onValueChange = { mac = it.trim(); store.mac = it.trim() },
                    label = { Text("TV MAC address (optional, for power on)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    @Composable
    private fun TvCard(tv: FoundTv, onClick: () -> Unit) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Key)
                .clickable(onClick = onClick).padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(Icons.Default.Tv, null, tint = Color.White, modifier = Modifier.size(32.dp))
            Column(Modifier.weight(1f)) {
                Text(tv.name, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text(tv.host, color = Color.Gray, fontSize = 12.sp)
            }
            Icon(Icons.Default.KeyboardArrowRight, null, tint = Color.Gray)
        }
    }

    @Composable
    private fun PinEntry(tv: FoundTv, length: Int, error: String?, onSubmit: (String) -> Unit, onResend: () -> Unit, onCancel: () -> Unit) {
        var pin by remember(tv, error) { mutableStateOf("") }
        val focus = remember { androidx.compose.ui.focus.FocusRequester() }
        androidx.compose.runtime.LaunchedEffect(tv, error) { runCatching { focus.requestFocus() } }

        Text("Enter the code on your TV", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Text(
            if (length == 4) "${tv.name} is now showing a 4-digit code. Type it here."
            else "${tv.name} is now showing a 6-character code (numbers and letters A-F). Type it here.",
            color = Color.Gray, fontSize = 14.sp,
        )
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            androidx.compose.foundation.text.BasicTextField(
                value = pin,
                onValueChange = { v ->
                    pin = (if (length == 4) v.filter(Char::isDigit) else v.uppercase().filter { it in "0123456789ABCDEF" }).take(length)
                    if (pin.length == length) onSubmit(pin)
                },
                keyboardOptions = if (length == 4) KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
                    else KeyboardOptions(keyboardType = KeyboardType.Ascii, capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Characters, autoCorrect = false),
                singleLine = true,
                modifier = Modifier.focusRequester(focus),
                decorationBox = {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        repeat(length) { i ->
                            val active = i == pin.length
                            Box(
                                Modifier.size(width = if (length == 4) 58.dp else 46.dp, height = 70.dp).clip(RoundedCornerShape(14.dp))
                                    .background(if (active) Color(0xFF2D333B) else Key),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(pin.getOrNull(i)?.toString() ?: "", color = Color.White, fontSize = 32.sp,
                                    fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                },
            )
        }
        error?.let { Text(it, color = Color(0xFFFF7B72), fontSize = 14.sp) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onResend) { Text("Show a new code") }
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}

