package com.signboard.player

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.google.gson.Gson
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        const val NSD_SERVICE_TYPE = "_signboard._tcp."
    }

    private lateinit var store: PlaylistStore
    private lateinit var rootContainer: FrameLayout
    private lateinit var contentContainer: FrameLayout
    private lateinit var slideImageView: ImageView
    private lateinit var videoPlayerView: PlayerView
    private lateinit var alertBanner: TextView
    private lateinit var tickerBar: TextView
    private lateinit var setupOverlay: LinearLayout
    private lateinit var qrImageView: ImageView
    private lateinit var connectionInfoText: TextView
    private lateinit var statusBadge: TextView

    private var exoPlayer: ExoPlayer? = null
    private var httpServer: LocalSignageServer? = null
    private var bleServer: BleSignageServer? = null
    private var airLinkEngine: NearbySignageEngine? = null
    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var nsdManager: NsdManager? = null
    private var nsdRegListener: NsdManager.RegistrationListener? = null

    private var hotspotSsid: String = ""
    private var hotspotPass: String = ""
    private var bleActive: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val gson = Gson()

    private var currentState = SignageState()
    private var currentSlideIndex = 0
    private var lastTapTime = 0L

    private val slideRunnable = Runnable { advanceSlide() }
    private val hideAlertRunnable = Runnable { alertBanner.visibility = View.GONE }
    private val hideBadgeRunnable = Runnable { statusBadge.visibility = View.GONE }
    private val cloudPollRunnable = object : Runnable {
        override fun run() {
            pollCloudIfConfigured()
            mainHandler.postDelayed(this, 45_000L)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        startWirelessServices()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        store = PlaylistStore(this)

        rootContainer = findViewById(R.id.rootContainer)
        contentContainer = findViewById(R.id.contentContainer)
        slideImageView = findViewById(R.id.slideImageView)
        videoPlayerView = findViewById(R.id.videoPlayerView)
        alertBanner = findViewById(R.id.alertBanner)
        tickerBar = findViewById(R.id.tickerBar)
        setupOverlay = findViewById(R.id.setupOverlay)
        qrImageView = findViewById(R.id.qrImageView)
        connectionInfoText = findViewById(R.id.connectionInfoText)
        statusBadge = findViewById(R.id.statusBadge)

        enterImmersiveMode()
        setupExoPlayer()

        rootContainer.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastTapTime < 350L) {
                toggleLocalHotspot()
            } else {
                toggleOverlay()
            }
            lastTapTime = now
        }

        findViewById<Button>(R.id.openControllerBtn).setOnClickListener {
            airLinkEngine?.stopAll()
            airLinkEngine = null
            unregisterNsd()
            startActivity(Intent(this, ControllerActivity::class.java))
        }

        currentState = store.load()
        applyStateToUi(currentState, restartSlides = true)

        requestRuntimePermissions()
        mainHandler.postDelayed(cloudPollRunnable, 15_000L)
    }

    override fun onResume() {
        super.onResume()
        if (httpServer != null) {
            if (airLinkEngine == null) startAirLink()
            if (nsdRegListener == null) registerNsdService()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU -> {
                toggleOverlay()
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                toggleLocalHotspot()
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun setupExoPlayer() {
        exoPlayer = ExoPlayer.Builder(this).build().apply {
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED && currentState.slides.size > 1) {
                        advanceSlide()
                    }
                }
            })
        }
        videoPlayerView.player = exoPlayer
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }

        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startWirelessServices()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startWirelessServices() {
        if (httpServer == null) {
            httpServer = LocalSignageServer(
                context = this,
                store = store,
                getConnectionMeta = { buildConnectionMeta() },
                onStateUpdated = { newState ->
                    runOnUiThread {
                        val slidesChanged = newState.slides != currentState.slides
                        currentState = newState
                        applyStateToUi(newState, restartSlides = slidesChanged)
                        showStatus("Display updated")
                    }
                },
                onFlashAlert = { msg, sec ->
                    runOnUiThread { showFlashAlert(msg, sec) }
                }
            )
            try {
                httpServer?.start()
            } catch (e: Exception) {
                showStatus("HTTP server error: ${e.message}")
            }
        }

        if (bleServer == null) {
            bleServer = BleSignageServer(
                context = this,
                getConnectionJson = { gson.toJson(buildConnectionMeta()) },
                onCommandReceived = { cmdJson ->
                    runOnUiThread { handleWirelessCommand(cmdJson) }
                }
            )
            bleActive = bleServer?.start() == true
        }

        registerNsdService()
        startAirLink()
        refreshOverlayInfo()
    }

    private fun registerNsdService() {
        if (nsdRegListener != null) return
        try {
            nsdManager = getSystemService(Context.NSD_SERVICE) as? NsdManager
            val info = NsdServiceInfo().apply {
                serviceName = "SignBoard-${Build.MODEL.replace(" ", "").take(14)}"
                serviceType = NSD_SERVICE_TYPE
                port = 8080
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            }
            nsdRegListener = listener
            nsdManager?.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {}
    }

    private fun unregisterNsd() {
        try {
            nsdRegListener?.let { nsdManager?.unregisterService(it) }
        } catch (_: Exception) {
        } finally {
            nsdRegListener = null
        }
    }

    private fun startAirLink() {
        if (airLinkEngine != null) return
        airLinkEngine = NearbySignageEngine(this, store).apply {
            onStatus = { msg -> runOnUiThread { showStatus(msg) } }
            onCommandReceived = { cmd ->
                runOnUiThread { handleWirelessCommand(cmd) }
            }
            onSlideReceived = { slide ->
                runOnUiThread {
                    currentState = currentState.copy(slides = currentState.slides + slide)
                    store.save(currentState)
                    applyStateToUi(currentState, restartSlides = true)
                    showStatus("AirLink Received: ${slide.label}")
                }
            }
            startAdvertising()
        }
    }

    private fun handleWirelessCommand(json: JSONObject) {
        when (json.optString("cmd")) {
            "clear_slides" -> {
                currentState.slides.forEach { store.deleteMediaFile(it.filename) }
                currentState = currentState.copy(slides = emptyList())
                store.save(currentState)
                applyStateToUi(currentState, restartSlides = true)
                showStatus("Slides cleared")
            }
            "ticker" -> {
                val ticker = TickerConfig(
                    enabled = json.optBoolean("enabled", true),
                    text = json.optString("text", currentState.ticker.text),
                    bgColor = json.optString("bg", currentState.ticker.bgColor),
                    textColor = json.optString("fg", currentState.ticker.textColor)
                )
                currentState = currentState.copy(ticker = ticker)
                store.save(currentState)
                applyTicker(ticker)
                showStatus("Live Ticker Updated")
            }
            "alert" -> {
                val msg = json.optString("text", "")
                val sec = json.optInt("seconds", 15).coerceIn(3, 120)
                if (msg.isNotEmpty()) showFlashAlert(msg, sec)
            }
            "rotate" -> {
                val deg = json.optInt("deg", 0)
                if (deg in listOf(0, 90, 180, 270)) {
                    currentState = currentState.copy(rotation = deg)
                    store.save(currentState)
                    applyRotation(deg)
                    showStatus("Rotated $deg deg")
                }
            }
            "hotspot" -> {
                val enable = json.optBoolean("enabled", true)
                if (enable) startLocalHotspot() else stopLocalHotspot()
            }
        }
    }

    private fun toggleLocalHotspot() {
        if (hotspotReservation != null) stopLocalHotspot() else startLocalHotspot()
    }

    @SuppressLint("MissingPermission")
    private fun startLocalHotspot() {
        if (hotspotReservation != null) return
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        try {
            wifiManager.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    hotspotReservation = reservation
                    extractHotspotCredentials(reservation)
                    runOnUiThread {
                        setupOverlay.visibility = View.VISIBLE
                        refreshOverlayInfo()
                        showStatus("Offline Hotspot ON: $hotspotSsid")
                    }
                }

                override fun onStopped() {
                    hotspotReservation = null
                    hotspotSsid = ""
                    hotspotPass = ""
                    runOnUiThread { refreshOverlayInfo() }
                }

                override fun onFailed(reason: Int) {
                    runOnUiThread { showStatus("Hotspot unavailable (code $reason). Use Wi-Fi.") }
                }
            }, mainHandler)
        } catch (_: SecurityException) {
            showStatus("Grant Nearby Wi-Fi / Location permission for Hotspot")
        }
    }

    private fun stopLocalHotspot() {
        hotspotReservation?.close()
        hotspotReservation = null
        hotspotSsid = ""
        hotspotPass = ""
        refreshOverlayInfo()
        showStatus("Offline Hotspot OFF")
    }

    @Suppress("DEPRECATION")
    private fun extractHotspotCredentials(reservation: WifiManager.LocalOnlyHotspotReservation) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val cfg = reservation.softApConfiguration
            hotspotSsid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cfg.wifiSsid?.toString()?.removeSurrounding("\"") ?: ""
            } else {
                cfg.ssid ?: ""
            }
            hotspotPass = cfg.passphrase ?: ""
        } else {
            val cfg = reservation.wifiConfiguration
            hotspotSsid = cfg?.SSID?.removeSurrounding("\"") ?: ""
            hotspotPass = cfg?.preSharedKey ?: ""
        }
    }

    private fun applyStateToUi(state: SignageState, restartSlides: Boolean) {
        applyRotation(state.rotation)
        applyTicker(state.ticker)

        if (state.slides.isEmpty()) {
            mainHandler.removeCallbacks(slideRunnable)
            exoPlayer?.stop()
            slideImageView.visibility = View.GONE
            videoPlayerView.visibility = View.GONE
            setupOverlay.visibility = View.VISIBLE
            refreshOverlayInfo()
        } else {
            setupOverlay.visibility = View.GONE
            if (restartSlides) {
                currentSlideIndex = 0
                showSlide(currentSlideIndex)
            }
        }
    }

    private fun showSlide(index: Int) {
        mainHandler.removeCallbacks(slideRunnable)
        val slides = currentState.slides
        if (slides.isEmpty()) return

        val safeIndex = index % slides.size
        currentSlideIndex = safeIndex
        val slide = slides[safeIndex]
        val file = store.getMediaFile(slide.filename)

        if (!file.exists()) {
            if (slides.size > 1) mainHandler.postDelayed(slideRunnable, 1000L)
            return
        }

        if (slide.type == "video") {
            slideImageView.visibility = View.GONE
            videoPlayerView.visibility = View.VISIBLE
            exoPlayer?.apply {
                stop()
                clearMediaItems()
                setMediaItem(MediaItem.fromUri(file.toURI().toString()))
                repeatMode = if (slides.size == 1) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                prepare()
                playWhenReady = true
            }
        } else {
            exoPlayer?.pause()
            videoPlayerView.visibility = View.GONE
            slideImageView.visibility = View.VISIBLE

            val bmp = decodeSampledBitmap(file, 1920, 1080)
            if (bmp != null) {
                slideImageView.setImageBitmap(bmp)
            }
            if (slides.size > 1) {
                mainHandler.postDelayed(slideRunnable, slide.durationSec * 1000L)
            }
        }
    }

    private fun advanceSlide() {
        if (currentState.slides.size <= 1) return
        currentSlideIndex = (currentSlideIndex + 1) % currentState.slides.size
        showSlide(currentSlideIndex)
    }

    private fun applyTicker(ticker: TickerConfig) {
        if (ticker.enabled && ticker.text.isNotBlank()) {
            tickerBar.text = "   ${ticker.text}   •   ${ticker.text}   •   ${ticker.text}   "
            try { tickerBar.setBackgroundColor(Color.parseColor(ticker.bgColor)) } catch (_: Exception) {}
            try { tickerBar.setTextColor(Color.parseColor(ticker.textColor)) } catch (_: Exception) {}
            tickerBar.visibility = View.VISIBLE
            tickerBar.isSelected = true
        } else {
            tickerBar.visibility = View.GONE
        }
    }

    private fun showFlashAlert(text: String, seconds: Int) {
        mainHandler.removeCallbacks(hideAlertRunnable)
        alertBanner.text = text
        alertBanner.visibility = View.VISIBLE
        mainHandler.postDelayed(hideAlertRunnable, seconds * 1000L)
    }

    private fun applyRotation(deg: Int) {
        rootContainer.post {
            val w = rootContainer.width
            val h = rootContainer.height
            if (w == 0 || h == 0) return@post

            val params = contentContainer.layoutParams as FrameLayout.LayoutParams
            if (deg == 90 || deg == 270) {
                params.width = h
                params.height = w
            } else {
                params.width = ViewGroup.LayoutParams.MATCH_PARENT
                params.height = ViewGroup.LayoutParams.MATCH_PARENT
            }
            contentContainer.layoutParams = params
            contentContainer.rotation = deg.toFloat()
        }
    }

    private fun toggleOverlay() {
        if (setupOverlay.visibility == View.VISIBLE && currentState.slides.isNotEmpty()) {
            setupOverlay.visibility = View.GONE
        } else {
            refreshOverlayInfo()
            setupOverlay.visibility = View.VISIBLE
        }
    }

    private fun buildConnectionMeta(): Map<String, String> {
        val ip = getDeviceIpv4() ?: "192.168.43.1"
        return mapOf(
            "url" to "http://$ip:8080",
            "ip" to ip,
            "hotspotSsid" to hotspotSsid,
            "hotspotPass" to hotspotPass,
            "bleActive" to bleActive.toString()
        )
    }

    private fun refreshOverlayInfo() {
        val meta = buildConnectionMeta()
        val url = meta["url"] ?: "http://192.168.43.1:8080"

        val lines = StringBuilder()
        lines.append("Display Name: SignBoard-${Build.MODEL}\n")
        lines.append("Wi-Fi URL: $url\n")
        if (hotspotSsid.isNotEmpty()) {
            lines.append("\nOffline Wi-Fi Hotspot ACTIVE:\nSSID: $hotspotSsid\nPassword: $hotspotPass\n")
        }
        lines.append("\nBluetooth LE: ${if (bleActive) "READY" else "Unavailable"}")

        connectionInfoText.text = lines.toString()
        qrImageView.setImageBitmap(generateQrBitmap(url, 420))
    }

    private fun pollCloudIfConfigured() {
        val cloudBase = currentState.cloudUrl.trimEnd('/')
        if (cloudBase.isEmpty()) return

        bgExecutor.execute {
            try {
                val manifestText = URL("$cloudBase/api/manifest").readText()
                val remoteState = gson.fromJson(manifestText, SignageState::class.java) ?: return@execute

                for (slide in remoteState.slides) {
                    val localFile = store.getMediaFile(slide.filename)
                    if (!localFile.exists()) {
                        val tmp = File(localFile.parentFile, "${slide.filename}.dl")
                        URL("$cloudBase/media/${slide.filename}").openStream().use { input ->
                            FileOutputStream(tmp).use { output -> input.copyTo(output) }
                        }
                        tmp.renameTo(localFile)
                    }
                }

                val merged = remoteState.copy(cloudUrl = currentState.cloudUrl)
                if (merged != currentState) {
                    store.save(merged)
                    runOnUiThread {
                        val slidesChanged = merged.slides != currentState.slides
                        currentState = merged
                        applyStateToUi(merged, restartSlides = slidesChanged)
                        showStatus("Synced from Cloud")
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun decodeSampledBitmap(file: File, reqWidth: Int, reqHeight: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            var inSampleSize = 1
            if (opts.outHeight > reqHeight || opts.outWidth > reqWidth) {
                val halfH = opts.outHeight / 2
                val halfW = opts.outWidth / 2
                while ((halfH / inSampleSize) >= reqHeight && (halfW / inSampleSize) >= reqWidth) {
                    inSampleSize *= 2
                }
            }
            val decodeOpts = BitmapFactory.Options().apply { this.inSampleSize = inSampleSize }
            BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
        } catch (_: Exception) {
            null
        }
    }

    private fun generateQrBitmap(text: String, size: Int): Bitmap {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        return bmp
    }

    private fun getDeviceIpv4(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            var fallback: String? = null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (iface.name.contains("wlan") || iface.name.contains("ap")) return ip
                        fallback = ip
                    }
                }
            }
            fallback
        } catch (_: Exception) {
            null
        }
    }

    private fun showStatus(msg: String) {
        mainHandler.removeCallbacks(hideBadgeRunnable)
        statusBadge.text = msg
        statusBadge.visibility = View.VISIBLE
        mainHandler.postDelayed(hideBadgeRunnable, 4000L)
    }

    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        exoPlayer?.release()
        httpServer?.stop()
        bleServer?.stop()
        airLinkEngine?.stopAll()
        unregisterNsd()
        hotspotReservation?.close()
        bgExecutor.shutdownNow()
    }
}
