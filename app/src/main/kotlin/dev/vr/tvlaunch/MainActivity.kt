package dev.vr.tvlaunch

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityOptions
import android.app.Dialog
import android.app.usage.UsageStatsManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LightingColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.TransitionDrawable
import android.media.tv.TvContract
import android.media.tv.TvInputManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.text.format.DateFormat
import android.widget.ImageView
import android.widget.TextView
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private lateinit var shelf: Shelf
    private lateinit var photos: Photos
    private val io = Executors.newSingleThreadExecutor()
    /** Network calls get their own thread: on the shared one, a slow weather fetch kept the tiles from appearing. */
    private val net = Executors.newSingleThreadExecutor()

    /** Drawables are expensive to load, so entries are cached by package and only rebuilt when the installed set changes. */
    @Volatile private var entries: Map<String, AppEntry> = emptyMap()
    /** PackageManager's change counter at the last tile build, and when the ranking was last read. */
    private var packageSeq = 0
    private var rankedAt = 0L

    private companion object {
        const val TEST_MS = 4000L
        /** Usage ranking moves slowly; re-reading 30 days of usage stats on every Home press is wasted work. */
        val RANK_MS = TimeUnit.MINUTES.toMillis(15)
        val DPAD = KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT
        const val IDLE_MS = 12_000L
        val WEATHER_MS = TimeUnit.HOURS.toMillis(1)
    }

    /** Fallback ranking signal when usage access is not granted: launches made through this launcher. */
    private val launches by lazy { getSharedPreferences("usage", MODE_PRIVATE) }
    private val prefs by lazy { getSharedPreferences("launcher", MODE_PRIVATE) }
    private var hidden: Set<String>
        get() = prefs.getStringSet("hidden", emptySet())!!
        set(v) = prefs.edit().putStringSet("hidden", v).apply()
    /** Packages the user arranged by hand; they lead the grid, the rest follow by use. */
    private var pinned: List<String>
        get() = prefs.getString("order", "")!!.split('\n').filter { it.isNotEmpty() }
        set(v) = prefs.edit().putString("order", v.joinToString("\n")).apply()

    private lateinit var controlBtn: View
    private lateinit var controls: ControlCenter
    private lateinit var popover: View
    private lateinit var netBtn: View
    private lateinit var popNet: TextView
    private lateinit var popVpn: TextView
    private lateinit var popRate: TextView
    private lateinit var timerTile: ControlCenter.Tile
    private lateinit var vpnDot: View
    private var vpnUp = false
    private var vpnCountry: String? = null
    private var online = true

    /** Green dot on the globe while any VPN tunnel is up; the system does not say which app owns it. */
    private val vpnWatch = object : ConnectivityManager.NetworkCallback() {
        private val up = HashSet<Network>()
        override fun onAvailable(n: Network) { up += n; set() }
        override fun onLost(n: Network) { up -= n; set() }
        /** Call on unregister: onLost never arrives for a tunnel that drops while the callback is off. */
        fun reset() { up.clear(); set() }
        private fun set() = vpnDot.post {
            val now = up.isNotEmpty()
            if (now != vpnUp) { vpnUp = now; vpnCountry = null; if (popover.isShown && resumed) showPopover() }
            vpnDot.visibility = if (now) View.VISIBLE else View.GONE
        }
    }
    private val vpnRequest = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()

    private val netWatch = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { online = true }
        override fun onLost(n: Network) { online = false }
        override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) { online = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
    }

    private var speedMbps = 0; private var speedAt = 0L; private var testing = false

    /** Short burst download from Cloudflare, measured for at most TEST_MS; cached for two minutes. */
    private fun speedTest() {
        if (testing) { popRate.text = getString(R.string.speed_testing); return }
        if (System.currentTimeMillis() - speedAt < 120_000) { popRate.text = speedText(); return }
        testing = true; popRate.text = getString(R.string.speed_testing)
        net.execute {
            var bytes = 0L; val t0 = System.nanoTime()
            try {
                val c = java.net.URL("https://speed.cloudflare.com/__down?bytes=25000000").openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 4000; c.readTimeout = 4000
                c.inputStream.use { s -> val buf = ByteArray(64 * 1024)
                    while (System.nanoTime() - t0 < TEST_MS * 1_000_000L) { val n = s.read(buf); if (n <= 0) break; bytes += n } }
                c.disconnect()
            } catch (_: Exception) { }
            val secs = (System.nanoTime() - t0) / 1e9
            speedMbps = if (bytes > 0) (bytes * 8 / 1e6 / secs).toInt() else 0
            speedAt = System.currentTimeMillis(); testing = false
            popRate.post { popRate.text = speedText() }
        }
    }
    /** Netflix/YouTube guidance: 25 for 4K HDR, 15 for 4K, 5 for 1080p, 3 for 720p. */
    private fun speedText(): String {
        if (speedMbps <= 0) return getString(R.string.net_offline)
        val quality = when { speedMbps >= 25 -> "4K HDR"; speedMbps >= 15 -> "4K"; speedMbps >= 5 -> "1080p"; speedMbps >= 3 -> "720p"; else -> "SD" }
        return getString(R.string.rate_quality, speedMbps, quality)
    }

    private fun showPopover() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        popNet.text = getString(when {
            !online || caps == null -> R.string.net_offline
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> R.string.net_wifi
            else -> R.string.net_ethernet
        })
        popVpn.text = when { !vpnUp -> getString(R.string.vpn_off); vpnCountry == null -> getString(R.string.vpn_on); else -> getString(R.string.vpn_country, vpnCountry) }
        popover.visibility = View.VISIBLE
        popover.animate().alpha(1f).setDuration(160).start()
        speedTest()
        if (vpnUp && vpnCountry == null) net.execute {
            // ipwho.is goes by IP registration, which is how VPN providers label virtual locations; ipinfo is the fallback.
            val country = (fetch("https://ipwho.is/?fields=country_code")?.let { json(it)?.optString("country_code") }
                ?.takeIf { it.length == 2 } ?: fetch("https://ipinfo.io/country")?.trim())
                ?.takeIf { it.length == 2 }?.let { java.util.Locale("", it).displayCountry }
            popVpn.post { if (vpnUp && country != null) { vpnCountry = country; popVpn.text = getString(R.string.vpn_country, country) } }
        }
    }

    /** A captive portal answers 200 with HTML; that must not take the launcher down. */
    private fun json(s: String) = try { org.json.JSONObject(s) } catch (_: Exception) { null }

    private fun fetch(url: String): String? = try {
        (java.net.URL(url).openConnection() as java.net.HttpURLConnection).run {
            connectTimeout = 5000; readTimeout = 5000
            setRequestProperty("User-Agent", "LilLauncher (Android TV)")  // OpenStreetMap refuses requests without one
            try { inputStream.use { it.readBytes().toString(Charsets.UTF_8) } } finally { disconnect() }
        }
    } catch (_: Exception) { null }

    private fun hidePopover() {
        popover.animate().alpha(0f).setDuration(120).withEndAction { popover.visibility = View.INVISIBLE }.start()
    }

    private fun buildControls() {
        fun tile(icon: Int, label: Int, big: Boolean = false, act: () -> Unit) =
            ControlCenter.Tile(this, icon, getString(label), big).apply { setOnClickListener { act() } }
        fun settings(action: String): () -> Unit = { open(Intent(action)) }
        timerTile = tile(R.drawable.ic_timer, R.string.sleep_timer) { timerMenu() }
        val more = mutableListOf(timerTile)
        // TVs with HDMI ports only; boxes like the Shield have none.
        if (inputs.isNotEmpty()) more += tile(R.drawable.ic_input, R.string.inputs) { inputMenu() }
        more += tile(R.drawable.ic_gear, R.string.settings, act = settings(Settings.ACTION_SETTINGS)).apply { setOnLongClickListener { options(); true } }
        updateTile = newVersion?.let { v -> tile(R.drawable.ic_update, R.string.update) { installUpdate() }.apply { sub(v) } }
        updateTile?.let { more += it }
        updateDot.visibility = if (newVersion != null) View.VISIBLE else View.GONE
        controls.fill(tile(R.drawable.ic_power, R.string.sleep, big = true) { sleep() }, more, first = timerTile)
    }

    // Updates: a tile in the control center and a dot on its button, only while a newer release waits.
    private lateinit var updateDot: View
    private var updateTile: ControlCenter.Tile? = null
    private var newVersion: String? = null
    private var updating = false

    private fun checkUpdate() {
        if (updating) return
        if (Update.due(this)) net.execute {
            if (Update.due(this)) fetch(Update.LATEST)?.let(::json)?.let { Update.remember(this, it) }
            controls.post { showUpdate() }
        } else showUpdate()
    }

    private fun showUpdate() {
        val v = Update.ready(this)
        if (v == newVersion || updating || isDestroyed) return
        newVersion = v
        buildControls(); if (controls.isOpen) showTimer(); rebake()
    }

    private fun installUpdate() {
        if (updating) return
        updating = true
        updateTile?.sub(getString(R.string.update_progress, 0))
        Update.prompt = null; Update.onPrompt = ::showPrompt; Update.onFail = { endUpdate(false) }
        Thread {  // its own, so that the weather and the speed test need not wait for it
            try {
                Update.install(applicationContext) { p -> controls.post { if (updating) updateTile?.sub(getString(R.string.update_progress, p)) } }
                controls.post { endUpdate(true) }  // Android's prompt takes over; leaving it must not lock the tile
            }
            catch (_: Exception) { controls.post { endUpdate(false) } }
        }.start()
    }

    private fun showPrompt() {
        if (!resumed) return
        val i = Update.prompt ?: return
        Update.prompt = null
        if (!start(i)) endUpdate(false)
    }

    private fun endUpdate(ok: Boolean) {
        updating = false
        updateTile?.sub(if (ok) newVersion else getString(R.string.update_failed))
    }

    /** The one open menu, so that Home can close it. */
    private var openMenu: Dialog? = null
    private fun showMenu(title: String, rows: List<Pair<String, () -> Unit>>) { openMenu = menu(title, rows) }
    private var resumed = false

    private fun openControls() { showTimer(); controls.open() }
    private fun closeControls() { controls.close(); controlBtn.requestFocus() }

    private fun showTimer() = timerTile.sub(SleepTimer.left(this).let { if (it == 0) getString(R.string.off) else getString(R.string.minutes, it) })
    private fun timerMenu() = showMenu(getString(R.string.sleep_timer), listOf(0, 15, 30, 60, 90, 120).map { m ->
        (if (m == 0) getString(R.string.off) else getString(R.string.minutes, m)) to {
            // Without the grant the timer could not do anything when it ends, so say so now.
            if (m > 0 && !SleepService.canSleep(this)) sleep() else { SleepTimer.set(this, m); showTimer() }
        }
    })

    /** Without the secure-settings grant, opens the settings where the sleep service can be switched on by hand. */
    private fun sleep() { SleepTimer.set(this, 0); if (!SleepService.sleep(this)) open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }

    // Move mode: the picked tile wiggles and follows the D-pad until Select or Back.
    private var moving = -1
    private var swallowUp = -1
    private var wiggle: ValueAnimator? = null
    private var movingTile: View? = null

    private fun startMove(e: AppEntry) {
        val i = shelf.items.indexOf(e)
        val tile = shelf.tile(i) ?: return
        moving = i; movingTile = tile
        tile.requestFocus()
        wiggle = ObjectAnimator.ofFloat(tile, View.ROTATION, -1.2f, 1.2f).apply {
            duration = 130; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE; start()
        }
    }

    private fun moveKey(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_UP) { if (e.keyCode == swallowUp) swallowUp = -1; return true }
        when (e.keyCode) {
            in DPAD -> moving = shelf.move(moving, e.keyCode)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BACK -> { swallowUp = e.keyCode; endMove() }
        }
        return true
    }

    private fun endMove() {
        wiggle?.cancel(); wiggle = null
        movingTile?.rotation = 0f
        movingTile = null
        val apps = shelf.items.map { it.pkg }
        pinned = apps.take(maxOf(pinned.count { it in apps }, moving + 1))
        moving = -1
        refresh()
    }

    // Weather and the sun: current conditions and the next sunrise or sunset under the greeting, refreshed at most hourly.
    private lateinit var weather: TextView
    private lateinit var city: TextView

    /**
     * Android 14 regional preferences put the temperature unit on the locale as the "mu" extension. Older systems
     * have no such setting, and the region alone is a poor guess, so they stay on Celsius.
     */
    private fun fahrenheit() = java.util.Locale.getDefault(java.util.Locale.Category.FORMAT).getUnicodeLocaleType("mu") == "fahrenhe"

    private fun updateWeather() {
        val f = fahrenheit()
        val key = if (f) "sky_f" else "sky_c"  // one cache per unit, so changing the setting refetches
        showWeather(key)
        val now = System.currentTimeMillis()
        val fresh = now - prefs.getLong("${key}_at", 0) < WEATHER_MS
        if (fresh && prefs.contains("city")) return
        net.execute {
            val (lat, lon) = locate() ?: return@execute
            city.post { showCity() }
            if (fresh) return@execute  // only the city was missing
            val res = fetch("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code" +
                "&daily=sunrise,sunset&forecast_days=2&timezone=auto" + if (f) "&temperature_unit=fahrenheit" else "")?.let { json(it) } ?: return@execute
            val cur = res.optJSONObject("current") ?: return@execute
            val temp = cur.optDouble("temperature_2m").takeIf { !it.isNaN() } ?: return@execute
            val text = getString(R.string.weather, temp.roundToInt(), getString(sky(cur.optInt("weather_code"))))
            // The place's time zone, then sunrise and sunset for today and tomorrow in its local time ("2026-10-19T07:22").
            val d = res.optJSONObject("daily")
            val sun = listOf(res.optString("timezone")) + (0..1).flatMap { i -> listOf(d?.optJSONArray("sunrise")?.optString(i), d?.optJSONArray("sunset")?.optString(i)) }
            val sunText = sun.takeIf { l -> l.all { !it.isNullOrEmpty() } }?.joinToString(" ")
            prefs.edit().putString(key, text).putString("${key}_sun", sunText).putLong("${key}_at", now).apply()
            weather.post { showWeather(key) }
        }
    }

    private fun showWeather(key: String) {
        weather.text = listOfNotNull(prefs.getString(key, null), sunText(prefs.getString("${key}_sun", null))).joinToString("  ·  ")
    }

    /**
     * The next sunrise or sunset from two cached days, read in the place's own time zone; the clock shown is the
     * device's. Null when both days have passed.
     */
    private fun sunText(sun: String?): String? {
        val parts = sun?.split(' ')?.takeIf { it.size == 5 } ?: return null
        val zone = try { ZoneId.of(parts[0]) } catch (_: Exception) { return null }
        val times = parts.drop(1).map { try { LocalDateTime.parse(it).atZone(zone) } catch (_: Exception) { return null } }
        val now = ZonedDateTime.now(zone)
        val i = times.indexOfFirst { it.isAfter(now) }.takeIf { it >= 0 } ?: return null
        val res = when { i % 2 == 1 -> R.string.sunset; times[i].toLocalDate() == now.toLocalDate() -> R.string.sunrise; else -> R.string.sunrise_tomorrow }
        if (i == 3 && times[i].toLocalDate() != now.toLocalDate()) return null  // a sunset tomorrow means the cache is a day old
        return getString(res, DateFormat.getTimeFormat(this).format(Date.from(times[i].toInstant())))
    }

    /**
     * The name set in the TV's settings ("Living room"), which can change while Home is away. The factory default is
     * the bare model word ("SHIELD"), so that one gets the maker in front: "Nvidia Shield".
     */
    private fun deviceName(): String {
        val name = Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)?.trim().orEmpty()
        val model = android.os.Build.MODEL.substringBefore(' ')
        if (name.isNotEmpty() && !name.equals(model, ignoreCase = true)) return name
        fun word(w: String) = w.lowercase().replaceFirstChar { it.titlecase() }
        return "${word(android.os.Build.MANUFACTURER)} ${word(model)}"
    }

    /** Blank until the city is known: the time zone's city is often hundreds of miles off. */
    private fun showCity() {
        val name = prefs.getString("city", null)
        city.text = name
        city.visibility = if (name.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    // Greeting: follows the clock, checked on every minute tick.
    private lateinit var greeting: TextView
    private lateinit var subtitle: TextView
    private val tick = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { updateGreeting(); if (controls.isOpen) showTimer() }
    }

    private fun updateGreeting() {
        val (g, sub) = when (LocalTime.now().hour) {
            in 5..11 -> R.string.greet_morning to R.string.sub_morning
            in 12..16 -> R.string.greet_afternoon to R.string.sub_afternoon
            in 17..21 -> R.string.greet_evening to R.string.sub_evening
            else -> R.string.greet_night to R.string.sub_night
        }
        greeting.setText(g); subtitle.setText(sub)
        showWeather(if (fahrenheit()) "sky_f" else "sky_c")  // the sun line moves on with the clock
    }

    /**
     * The exit IP of a VPN would put the weather in another country, so the IP location is only trusted, and
     * remembered, while no tunnel is up; a TV does not move, so one lookup is enough. Until then the time zone's city stands in.
     */
    private fun locate(): Pair<String, String>? {
        val cm = getSystemService(ConnectivityManager::class.java)
        val vpn = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        if (!vpn && !prefs.contains("loc")) fetch("https://ipwho.is/?fields=success,latitude,longitude")?.let { json(it) }
            ?.takeIf { it.optBoolean("success") && it.has("latitude") && it.has("longitude") }
            ?.let { prefs.edit().putString("loc", "${it.optDouble("latitude")},${it.optDouble("longitude")}").apply() }
        prefs.getString("loc", null)?.split(',')?.let { (lat, lon) ->
            // The city name comes from the remembered coordinates, never from the IP, so a VPN cannot move it.
            if (!prefs.contains("city")) fetch("https://nominatim.openstreetmap.org/reverse?format=json&zoom=10&lat=$lat&lon=$lon" +
                    "&accept-language=" + java.util.Locale.getDefault().toLanguageTag())
                ?.let { json(it)?.optString("name") }?.takeIf { it.isNotBlank() }
                ?.let { prefs.edit().putString("city", it).apply() }
            return lat to lon
        }
        val city = java.util.TimeZone.getDefault().id.substringAfterLast('/').replace('_', ' ')
        return fetch("https://geocoding-api.open-meteo.com/v1/search?count=1&name=" + java.net.URLEncoder.encode(city, "UTF-8"))
            ?.let { json(it)?.optJSONArray("results")?.optJSONObject(0) }
            ?.takeIf { it.has("latitude") && it.has("longitude") }
            ?.let { it.optDouble("latitude").toString() to it.optDouble("longitude").toString() }
    }

    /** WMO weather codes, grouped the way Apple's Weather names them. */
    private fun sky(code: Int) = when (code) {
        0 -> R.string.sky_clear; 1 -> R.string.sky_mostly_clear; 2 -> R.string.sky_partly_cloudy; 3 -> R.string.sky_cloudy
        45, 48 -> R.string.sky_fog; in 51..57 -> R.string.sky_drizzle; in 71..77, 85, 86 -> R.string.sky_snow
        in 95..99 -> R.string.sky_storms; else -> R.string.sky_rain
    }

    // Photo caption: fades in after a quiet spell on the first screen, out on the next key.
    private lateinit var caption: TextView
    private val idle = Runnable {
        if (!caption.text.isNullOrEmpty() && moving < 0 && shelf.atTop() && !controls.isOpen)
            caption.animate().alpha(1f).setDuration(900).start()
    }
    private fun poke() {
        caption.removeCallbacks(idle)
        if (caption.alpha > 0f) caption.animate().alpha(0f).setDuration(200).start()
        caption.postDelayed(idle, IDLE_MS)
    }

    // Inputs: HDMI and other passthrough ports, for TVs whose stock launcher was the only way to switch.
    /** Input id to label; HDMI-CEC devices carry their own names. */
    private var inputs: List<Pair<String, String>> = emptyList()
    private val liveTv by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_LIVE_TV) }

    private fun updateInputs() {
        io.execute {
            val list = if (!liveTv) emptyList() else getSystemService(TvInputManager::class.java)?.tvInputList.orEmpty()
                .filter { it.isPassthroughInput && !it.isHidden(this) }
                .map { it.id to (it.loadCustomLabel(this) ?: it.loadLabel(this)).toString() }
            controls.post { if (list.isEmpty() != inputs.isEmpty()) { inputs = list; buildControls(); if (controls.isOpen) showTimer(); rebake() } else inputs = list }
        }
    }

    /** The TV's own input app tunes to a passthrough channel URI. */
    private fun inputMenu() {
        if (inputs.isEmpty()) return
        val list = inputs
        showMenu(getString(R.string.inputs), list.map { (id, label) ->
            label to { open(Intent(Intent.ACTION_VIEW, TvContract.buildChannelUriForPassthroughInput(id))) }
        })
    }

    /** False when the screen is missing or closed to us; firmware differs, and Home must not crash over it. */
    private fun start(i: Intent, options: Bundle? = null) = try { startActivity(i, options); true }
        catch (_: ActivityNotFoundException) { false } catch (_: SecurityException) { false }

    /** Starts [i], or the main Settings screen when nothing on this device handles it. */
    private fun open(i: Intent) {
        if (!start(i)) start(Intent(Settings.ACTION_SETTINGS))
    }

    private fun options() {
        val opts = mutableListOf<Pair<String, () -> Unit>>()
        if (hidden.any { it in entries }) opts += getString(R.string.hidden_apps) to ::unhideMenu
        if (pinned.isNotEmpty()) opts += getString(R.string.reset_order) to { pinned = emptyList(); refresh() }
        showMenu(getString(R.string.app_name), opts)
    }

    private val packageChanges = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { refresh() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadTick()
        setContentView(R.layout.activity_main)
        shelf = findViewById(R.id.shelf)
        shelf.onClick = ::launch
        shelf.onLong = ::tileMenu
        caption = findViewById(R.id.caption)
        weather = findViewById(R.id.weather)
        city = findViewById(R.id.city)
        greeting = findViewById(R.id.greeting)
        subtitle = findViewById(R.id.subtitle)
        vpnDot = findViewById(R.id.vpnDot)
        controls = findViewById(R.id.controls)
        controlBtn = findViewById<View>(R.id.controlBtn).apply { setOnClickListener { openControls() } }
        updateDot = findViewById(R.id.updateDot)
        newVersion = Update.ready(this)
        buildControls()
        popover = findViewById(R.id.popover); popNet = findViewById(R.id.popNet); popVpn = findViewById(R.id.popVpn); popRate = findViewById(R.id.popRate)
        netBtn = findViewById<View>(R.id.netBtn).apply {
            setOnFocusChangeListener { _, f -> if (f) showPopover() else hidePopover() }
            setOnClickListener { open(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        }
        SleepTimer.arm(this)
        // The panes' places on screen are needed to bake their glass, so the photo waits for the first layout.
        backdrop()
    }

    /**
     * The photo is sharp on the first screen and crossfades to its blurred, darkened copy as the rows move up. At
     * either end only one of the two is drawn.
     */
    private fun backdrop() {
        val ready = CountDownLatch(1)
        controls.post { ready.countDown() }
        val photo = findViewById<ImageView>(R.id.photo)
        val soft = findViewById<ImageView>(R.id.soft)
        soft.colorFilter = LightingColorFilter(0xFF6B6B6B.toInt(), 0)
        shelf.onProgress = { t ->
            soft.alpha = t
            soft.visibility = if (t > 0f) View.VISIBLE else View.INVISIBLE
            photo.visibility = if (t < 1f) View.VISIBLE else View.INVISIBLE
        }
        photos = Photos(photo, saturation = 1f, targetLuma = 140.0, shade = ::shade, onPhoto = { photoNow, dim, ms ->
            val blurred = Art.blur(photoNow, dim)
            if (!ready.await(5, TimeUnit.SECONDS) || controls.width == 0) return@Photos
            lastPhoto = photoNow to dim
            val glass = Glass(photoNow, dim)
            val panes = bake(glass, controls.area(), controls.panes())
            val at = RectF(popover.left.toFloat(), popover.top.toFloat(), popover.right.toFloat(), popover.bottom.toFloat())
            val pop = bake(glass, at, listOf(Glass.Pane(at, 20 * resources.displayMetrics.density)))
            shelf.post { popover.background = BitmapDrawable(resources, pop); showBaked(soft, blurred, panes, ms) }
        }, onShow = { caption.text = it })
    }

    @Volatile private var lastPhoto: Pair<Bitmap, Float>? = null
    private fun bake(g: Glass, area: RectF, panes: List<Glass.Pane>) = resources.displayMetrics.let {
        g.bake(area, panes, it.widthPixels, it.density, bevel = 13 * it.density, tone = 0.55f, lift = 0.05f)
    }

    /** New glass for the control center after its tiles changed; posted, so that they have their new places. */
    private fun rebake() = controls.post {
        val (photo, dim) = lastPhoto ?: return@post
        if (isDestroyed) return@post
        val area = controls.area(); val panes = controls.panes()
        io.execute { bake(Glass(photo, dim), area, panes).let { b -> controls.post { controls.setGlass(b) } } }
    }

    private var softNow: Drawable? = null
    private fun showBaked(soft: ImageView, blurred: Bitmap, panes: Bitmap, ms: Int) {
        controls.setGlass(panes)
        val d = BitmapDrawable(resources, blurred)
        soft.setImageDrawable(softNow?.takeIf { soft.isShown }  // a hidden fade would only start once scrolled to
            ?.let { TransitionDrawable(arrayOf(it, d)).apply { startTransition(ms) } } ?: d)
        softNow = d
    }

    /** Keeps the status line and the greeting readable on a bright photo: a soft shade from the top and the upper left. */
    private fun shade(c: Canvas) {
        val w = c.width.toFloat(); val h = c.height.toFloat()
        val p = Paint(Paint.DITHER_FLAG)
        p.shader = LinearGradient(0f, 0f, 0f, h * 0.24f, intArrayOf(0x73000000, 0x4D000000, 0x1A000000, 0), floatArrayOf(0f, 0.4f, 0.75f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h * 0.24f, p)
        p.shader = RadialGradient(0f, 0f, 1f, intArrayOf(0x8C000000.toInt(), 0x73000000, 0x40000000, 0x14000000, 0), floatArrayOf(0f, 0.35f, 0.65f, 0.85f, 1f), Shader.TileMode.CLAMP)
            .apply { setLocalMatrix(Matrix().apply { setScale(w * 0.55f, h * 0.55f); postTranslate(w * 0.1f, h * 0.27f) }) }
        c.drawRect(0f, 0f, w, h, p)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (controls.isOpen) showTimer()
        photos.start()
        registerReceiver(packageChanges, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED); addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        })
        getSystemService(ConnectivityManager::class.java).apply {
            registerNetworkCallback(vpnRequest, vpnWatch)
            registerDefaultNetworkCallback(netWatch)
        }
        registerReceiver(tick, IntentFilter(Intent.ACTION_TIME_TICK))
        updateGreeting()
        showCity()
        findViewById<TextView>(R.id.deviceName).text = deviceName()
        updateInputs()
        updateWeather()
        checkUpdate()
        showPrompt()
        poke()
        refreshIfStale()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        if (moving >= 0) endMove()
        caption.removeCallbacks(idle)
        photos.stop()
        unregisterReceiver(packageChanges)
        unregisterReceiver(tick)
        getSystemService(ConnectivityManager::class.java).apply { unregisterNetworkCallback(vpnWatch); unregisterNetworkCallback(netWatch) }
        vpnWatch.reset()
    }

    /**
     * Back on Home: rebuild only when an app was installed, updated or removed while we were away (the package
     * receiver is off then), or the ranking is old. Otherwise the tiles on screen are already right.
     */
    private fun refreshIfStale() {
        val changed = packageManager.getChangedPackages(packageSeq)
        if (changed != null) packageSeq = changed.sequenceNumber
        else if (shelf.items.isNotEmpty() && SystemClock.elapsedRealtime() - rankedAt < RANK_MS) return
        // An update keeps the package set but may bring a new banner, so drop the cache.
        refresh(reload = changed != null)
    }

    private fun refresh(reload: Boolean = false) {
        rankedAt = SystemClock.elapsedRealtime()
        io.execute {
            val apps = rankedApps(reload)
            shelf.post { render(apps) }
        }
    }

    private fun render(list: List<AppEntry>) {
        if (moving >= 0) return
        val old = shelf.items
        if (list == old) return
        // Keep focus on the same app when the ranking reshuffles tiles.
        val was = shelf.focused()
        val focused = was?.let { old.getOrNull(it)?.pkg }
        shelf.submit(list)
        val at = focused?.let { f -> list.indexOfFirst { it.pkg == f } }?.takeIf { it >= 0 }
        // The first fill also claims focus: the system would otherwise give it to the globe, the first focusable view.
        // A hidden or removed app leaves the focus on its neighbour. The control center keeps its own.
        if (!controls.isOpen && (was != null || old.isEmpty() || currentFocus == null)) shelf.focus(at ?: was ?: 0)
    }

    override fun onDestroy() { super.onDestroy(); Update.onPrompt = {}; Update.onFail = {}; openMenu?.dismiss(); photos.close(); io.shutdown(); net.shutdown() }

    private fun rankedApps(reload: Boolean = false): List<AppEntry> {
        val pm = packageManager
        val leanback = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        val resolved = pm.queryIntentActivities(leanback, 0)
            .filter { it.activityInfo.packageName != packageName }
            .distinctBy { it.activityInfo.packageName }
        if (reload || resolved.map { it.activityInfo.packageName }.toSet() != entries.keys) {
            val d = resources.displayMetrics.density * Shelf.FOCUS_SCALE  // sharp when lifted
            val w = (Shelf.TILE_W * d).roundToInt(); val h = (Shelf.TILE_H * d).roundToInt()
            entries = resolved.associate { ri ->
                val banner = ri.activityInfo.loadBanner(pm) ?: ri.activityInfo.applicationInfo.loadBanner(pm)
                val icon = ri.loadIcon(pm)
                // One app's broken artwork must not take Home down.
                val art = try { Art.tile(banner, icon, w, h, Shelf.RADIUS * d) } catch (_: RuntimeException) { Art.tile(null, ColorDrawable(0), w, h, Shelf.RADIUS * d) }
                ri.activityInfo.packageName to AppEntry(ri.activityInfo.packageName, ri.loadLabel(pm).toString(), art)
            }
        }
        val seconds = foregroundSeconds()
        val counts = launches.all
        val hide = hidden
        val pin = pinned.withIndex().associate { it.value to it.index }
        return entries.values
            .filter { it.pkg !in hide }
            .map { e -> Triple(seconds[e.pkg] ?: 0L, (counts[e.pkg] as? Int) ?: 0, e) }
            .sortedWith(compareBy<Triple<Long, Int, AppEntry>> { pin[it.third.pkg] ?: Int.MAX_VALUE }
                .thenByDescending { it.first }.thenByDescending { it.second }.thenBy { it.third.label.lowercase() })
            .map { it.third }
    }

    /** Foreground seconds per package over the last 30 days; empty when usage access is not granted. */
    private fun foregroundSeconds(): Map<String, Long> {
        val now = System.currentTimeMillis()
        return getSystemService(UsageStatsManager::class.java)
            .queryAndAggregateUsageStats(now - TimeUnit.DAYS.toMillis(30), now)
            .mapValues { it.value.totalTimeInForeground / 1000 }
    }

    private fun launch(e: AppEntry, tile: View) {
        val i = packageManager.getLeanbackLaunchIntentForPackage(e.pkg)
            ?: packageManager.getLaunchIntentForPackage(e.pkg) ?: return
        launches.edit().putInt(e.pkg, launches.getInt(e.pkg, 0) + 1).apply()
        start(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED),
            // The app grows out of its tile.
            ActivityOptions.makeScaleUpAnimation(tile, 0, 0, tile.width, tile.height).toBundle())
    }

    private fun tileMenu(e: AppEntry) {
        showMenu(e.label, listOf(
            getString(R.string.move) to { startMove(e) },
            getString(R.string.hide_app) to { hidden = hidden + e.pkg; refresh() },
            getString(R.string.app_info) to { open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${e.pkg}"))) },
        ))
    }

    /** Long-press on the gear: pick a hidden app to show it again. */
    private fun unhideMenu() {
        val entries = entries  // one snapshot: io may swap the map mid-menu
        val hide = hidden.filter { it in entries }.sortedBy { entries[it]!!.label.lowercase() }
        showMenu(getString(R.string.hidden_apps), hide.map { pkg -> entries[pkg]!!.label to { hidden = hidden - pkg; refresh() } })
    }

    /** The D-pad moves by index, not by the framework's geometric search: tiles in [Shelf], panes in [ControlCenter]. */
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN) poke()
        if (moving >= 0 || (e.keyCode == swallowUp && e.action == KeyEvent.ACTION_UP)) return moveKey(e)
        if (e.action != KeyEvent.ACTION_DOWN || e.keyCode !in DPAD) return super.dispatchKeyEvent(e)
        if (controls.isOpen) { controls.navigate(e); return true }
        if (shelf.focused() != null) {
            if (!shelf.navigate(e)) { tick(e); netBtn.requestFocus() }
            return true
        }
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> shelf.focus()
            KeyEvent.KEYCODE_DPAD_LEFT -> netBtn.requestFocus()
            KeyEvent.KEYCODE_DPAD_RIGHT -> controlBtn.requestFocus()
        }
        return true
    }

    /** Home while already home goes back to the first tile; coming back from an app stays on that app's tile. */
    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        val menu = openMenu?.takeIf { it.isShowing }?.also { it.dismiss() }
        if ((menu != null || hasWindowFocus()) && moving < 0) { controls.close(); shelf.focus(0) }
    }

    @Deprecated("Home never exits; the platform still routes Back here on this target")
    override fun onBackPressed() { if (controls.isOpen) closeControls() else if (!shelf.atTop()) shelf.focus(0) }
}
