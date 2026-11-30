package com.signboard.player

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.Executors

class ControllerActivity : AppCompatActivity() {

    private enum class ConnMode { NONE, WIFI, AIRLINK, BLE, DLNA }

    private data class DiscoveredDisplay(
        val key: String,
        val label: String,
        val mode: ConnMode,
        val endpointId: String = "",
        val host: String = "",
        val port: Int = 8080,
        val bleDevice: BluetoothDevice? = null,
        val dlnaDevice: DlnaDevice? = null
    )

    private lateinit var store: PlaylistStore
    private lateinit var engine: NearbySignageEngine
    private lateinit var dlnaCaster: DlnaSmartTvCaster
    private lateinit var statusText: TextView
    private lateinit var deviceList: LinearLayout
    private lateinit var inputMsg: EditText
    private lateinit var inputManualIp: EditText
    private lateinit var btnLoopDlna: Button

    private var fallbackServer: LocalSignageServer? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val scanPool = Executors.newFixedThreadPool(24)
    private val discovered = linkedMapOf<String, DiscoveredDisplay>()

    private var activeMode = ConnMode.NONE
    private var activeEndpointId: String? = null
    private var activeWifiBaseUrl: String? = null
    private var activeDlnaDevice: DlnaDevice? = null
    private var activeDisplayLabel: String = ""

    private var dlnaLoopActive = false
    private var dlnaLoopIndex = 0
    private val dlnaLoopRunnable = object : Runnable {
        override fun run() {
            if (!dlnaLoopActive || activeMode != ConnMode.DLNA) return
            val tv = activeDlnaDevice ?: return
            val slides = store.load().slides
            if (slides.isEmpty()) {
                stopDlnaLoop()
                toast("Add at least 1 photo/video first")
                return
            }
            val slide = slides[dlnaLoopIndex % slides.size]
            dlnaLoopIndex = (dlnaLoopIndex + 1) % slides.size
            castStoredFileToTv(tv, slide.filename, slide.type == "video", slide.label.ifEmpty { "SignBoard Ad" })
            val waitSec = if (slide.type == "video") 25 else slide.durationSec.coerceIn(5, 120)
            mainHandler.postDelayed(this, waitSec * 1000L)
        }
    }

    private var tvDiag = "Idle"
    private var wifiDiag = "Idle"
    private var airDiag = "Idle"
    private var bleDiag = "Idle"

    private var multicastLock: WifiManager.MulticastLock? = null
    private var nsdManager: NsdManager? = null
    private var nsdDiscoveryListener: NsdManager.DiscoveryListener? = null
    private val nsdResolveQueue = ArrayDeque<NsdServiceInfo>()
    private var isResolvingNsd = false

    private var bleScanner: BluetoothLeScanner? = null
    private var bleScanning = false
    private var bleGatt: BluetoothGatt? = null
    private var bleCmdChar: BluetoothGattCharacteristic? = null

    private var pickingVideo = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        startAllScans()
    }

    private val mediaPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val name = queryFilename(uri) ?: if (pickingVideo) "video.mp4" else "photo.jpg"
        when (activeMode) {
            ConnMode.DLNA -> {
                val tv = activeDlnaDevice ?: return@registerForActivityResult
                toast("Optimizing & casting $name to ${tv.friendlyName}...")
                saveUriAndCastToDlna(tv, uri, name, pickingVideo)
            }
            ConnMode.AIRLINK -> {
                val ep = activeEndpointId ?: return@registerForActivityResult
                val ok = engine.sendMediaUri(ep, uri, name, pickingVideo, 8, name)
                toast(if (ok) "Pushing $name offline via AirLink..." else "Failed to read file")
            }
            ConnMode.WIFI -> {
                val base = activeWifiBaseUrl ?: return@registerForActivityResult
                toast("Uploading $name over Wi-Fi...")
                sendWifiMedia(base, uri, name, pickingVideo)
            }
            ConnMode.BLE -> {
                toast("Bluetooth-only supports text tickers & alerts. Turn ON Wi-Fi or tap Wake Hotspot for photos/videos.")
            }
            ConnMode.NONE -> needConnect()
        }
    }

    private val bleScanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val uuids = result.scanRecord?.serviceUuids ?: return
            if (uuids.none { it.uuid == BleSignageServer.SERVICE_UUID }) return

            val device = result.device ?: return
            val addr = device.address ?: return
            val name = result.scanRecord?.deviceName ?: device.name ?: "SignBoard-$addr"
            val key = "ble_$addr"
            runOnUiThread {
                if (!discovered.containsKey(key)) {
                    discovered[key] = DiscoveredDisplay(
                        key = key,
                        label = "[Bluetooth Only] $name",
                        mode = ConnMode.BLE,
                        bleDevice = device
                    )
                    bleDiag = "Found $name"
                    renderDevices()
                    updateDiagStatus()
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            runOnUiThread {
                bleDiag = "Error $errorCode (Toggle Bluetooth OFF/ON)"
                updateDiagStatus()
            }
        }
    }

    private val bleGattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                bleGatt = gatt
                if (!gatt.requestMtu(512)) gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (activeMode == ConnMode.BLE) {
                    activeMode = ConnMode.NONE
                    bleCmdChar = null
                    runOnUiThread {
                        bleDiag = "Disconnected"
                        updateDiagStatus()
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val svc = gatt.getService(BleSignageServer.SERVICE_UUID)
            val ch = svc?.getCharacteristic(BleSignageServer.CHAR_CMD_UUID)
            if (ch != null) {
                bleCmdChar = ch
                activeMode = ConnMode.BLE
                runOnUiThread {
                    statusText.text = "CONNECTED (Bluetooth Only): $activeDisplayLabel\nInstant Tickers, Alerts & Hotspot Wake ready."
                    toast("Connected via Bluetooth!")
                }
            } else {
                runOnUiThread {
                    bleDiag = "Connected, service not found"
                    updateDiagStatus()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_controller)

        store = PlaylistStore(this)
        dlnaCaster = DlnaSmartTvCaster()

        statusText = findViewById(R.id.ctrlStatus)
        deviceList = findViewById(R.id.deviceListContainer)
        inputMsg = findViewById(R.id.inputLiveMsg)
        inputManualIp = findViewById(R.id.inputManualIp)
        btnLoopDlna = findViewById(R.id.btnLoopDlna)

        engine = NearbySignageEngine(this)
        engine.onStatus = { msg ->
            runOnUiThread {
                airDiag = msg
                updateDiagStatus()
            }
        }
        engine.onEndpointFound = { id, name ->
            runOnUiThread {
                val key = "air_$id"
                discovered[key] = DiscoveredDisplay(
                    key = key,
                    label = "[Offline BT+WiFi] $name",
                    mode = ConnMode.AIRLINK,
                    endpointId = id
                )
                airDiag = "Found $name"
                renderDevices()
                updateDiagStatus()
            }
        }
        engine.onEndpointLost = { id ->
            runOnUiThread {
                discovered.remove("air_$id")
                renderDevices()
            }
        }
        engine.onConnected = { id, name ->
            runOnUiThread {
                stopDlnaLoop()
                activeMode = ConnMode.AIRLINK
                activeEndpointId = id
                activeDisplayLabel = name
                statusText.text = "CONNECTED OFFLINE (BT + Wi-Fi Direct): $name"
                toast("Connected offline to $name!")
            }
        }
        engine.onDisconnected = { id ->
            runOnUiThread {
                if (activeEndpointId == id) {
                    activeEndpointId = null
                    if (activeMode == ConnMode.AIRLINK) activeMode = ConnMode.NONE
                }
                airDiag = "Disconnected"
                updateDiagStatus()
            }
        }

        findViewById<Button>(R.id.btnScan).setOnClickListener {
            ensurePermissionsAndScan()
        }

        findViewById<Button>(R.id.btnConnectIp).setOnClickListener {
            val raw = inputManualIp.text.toString().trim()
            if (raw.isEmpty()) {
                toast("Enter IP shown under Display QR (e.g. 192.168.1.15:8080)")
                return@setOnClickListener
            }
            val clean = raw.removePrefix("http://").removePrefix("https://").trimEnd('/')
            val withPort = if (clean.contains(":")) clean else "$clean:8080"
            connectWifiUrl("http://$withPort", "Manual Wi-Fi ($withPort)")
        }

        findViewById<Button>(R.id.btnPickPhoto).setOnClickListener {
            if (activeMode == ConnMode.NONE) {
                needConnect()
                return@setOnClickListener
            }
            pickingVideo = false
            mediaPicker.launch("image/*")
        }

        findViewById<Button>(R.id.btnPickVideo).setOnClickListener {
            if (activeMode == ConnMode.NONE) {
                needConnect()
                return@setOnClickListener
            }
            pickingVideo = true
            mediaPicker.launch("video/*")
        }

        btnLoopDlna.setOnClickListener {
            if (activeMode != ConnMode.DLNA || activeDlnaDevice == null) {
                toast("Select a [Smart TV - No APK] device from the scan list first")
                return@setOnClickListener
            }
            if (dlnaLoopActive) {
                stopDlnaLoop()
            } else {
                val slides = store.load().slides
                if (slides.isEmpty()) {
                    toast("Send at least 1 photo/video first")
                    return@setOnClickListener
                }
                dlnaLoopActive = true
                dlnaLoopIndex = 0
                btnLoopDlna.text = "Stop Smart TV Slideshow Loop (${slides.size} slides)"
                mainHandler.post(dlnaLoopRunnable)
            }
        }

        findViewById<Button>(R.id.btnSendTicker).setOnClickListener {
            val text = inputMsg.text.toString().trim()
            if (activeMode == ConnMode.DLNA) {
                val tv = activeDlnaDevice ?: return@setOnClickListener needConnect()
                if (text.isEmpty()) return@setOnClickListener toast("Type your sales message first")
                castGeneratedBannerToTv(tv, "SPECIAL OFFER", text, "#B91C1C", "#FACC15")
                return@setOnClickListener
            }
            sendAction(
                airAndBleCmd = JSONObject().apply {
                    put("cmd", "ticker")
                    put("enabled", text.isNotEmpty())
                    put("text", text)
                    put("bg", "#B91C1C")
                    put("fg", "#FFFFFF")
                },
                wifiPath = "/api/ticker",
                wifiJson = JSONObject().apply {
                    put("enabled", text.isNotEmpty())
                    put("text", text)
                    put("bgColor", "#B91C1C")
                    put("textColor", "#FFFFFF")
                },
                successMsg = "Scrolling ticker updated!"
            )
        }

        findViewById<Button>(R.id.btnSendAlert).setOnClickListener {
            val text = inputMsg.text.toString().trim()
            if (text.isEmpty()) {
                toast("Type an announcement message first")
                return@setOnClickListener
            }
            if (activeMode == ConnMode.DLNA) {
                val tv = activeDlnaDevice ?: return@setOnClickListener needConnect()
                castGeneratedBannerToTv(tv, "FLASH ALERT!", text, "#0F172A", "#38BDF8")
                return@setOnClickListener
            }
            sendAction(
                airAndBleCmd = JSONObject().apply {
                    put("cmd", "alert")
                    put("text", text)
                    put("seconds", 15)
                },
                wifiPath = "/api/alert",
                wifiJson = JSONObject().apply {
                    put("text", text)
                    put("seconds", 15)
                },
                successMsg = "Flash Alert Broadcasted!"
            )
        }

        findViewById<Button>(R.id.btnWakeHotspot).setOnClickListener {
            if (activeMode == ConnMode.BLE || activeMode == ConnMode.AIRLINK) {
                sendAction(
                    airAndBleCmd = JSONObject().apply {
                        put("cmd", "hotspot")
                        put("enabled", true)
                    },
                    wifiPath = "",
                    wifiJson = JSONObject(),
                    successMsg = "Hotspot wake command sent to Display!"
                )
            } else {
                toast("Connect via Bluetooth or AirLink first to wake the display's Hotspot")
            }
        }

        findViewById<Button>(R.id.btnClearSlides).setOnClickListener {
            if (activeMode == ConnMode.DLNA) {
                stopDlnaLoop()
                val cur = store.load()
                cur.slides.forEach { store.deleteMediaFile(it.filename) }
                store.save(cur.copy(slides = emptyList()))
                toast("Cleared local Smart TV playlist")
                return@setOnClickListener
            }
            sendAction(
                airAndBleCmd = JSONObject().put("cmd", "clear_slides"),
                wifiPath = "/api/clear",
                wifiJson = JSONObject(),
                successMsg = "Cleared all slides on display!"
            )
        }

        ensurePermissionsAndScan()
    }

    private fun stopDlnaLoop() {
        dlnaLoopActive = false
        mainHandler.removeCallbacks(dlnaLoopRunnable)
        btnLoopDlna.text = "Start Auto-Loop Slideshow on Smart TV (No APK)"
    }

    private fun updateDiagStatus() {
        if (activeMode != ConnMode.NONE) return
        statusText.text = "Smart TV (No APK): $tvDiag\nWi-Fi: $wifiDiag\nAirLink: $airDiag\nBLE: $bleDiag"
    }

    private fun ensurePermissionsAndScan() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startAllScans()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startAllScans() {
        stopDlnaLoop()
        activeMode = ConnMode.NONE
        discovered.clear()
        renderDevices()
        tvDiag = "Scanning Smart TVs (DLNA)..."
        wifiDiag = "Scanning mDNS + subnet..."
        airDiag = "Starting..."
        bleDiag = "Starting..."
        updateDiagStatus()

        acquireMulticastLock()
        startDlnaDiscovery()
        startNsdDiscovery()
        scanLocalWifiSubnet()
        engine.startDiscovery()
        startBleScan()
    }

    private fun startDlnaDiscovery() {
        dlnaCaster.discover(
            onDeviceFound = { tv ->
                runOnUiThread {
                    val key = "dlna_${tv.udn}"
                    discovered[key] = DiscoveredDisplay(
                        key = key,
                        label = "[Smart TV - No APK] ${tv.friendlyName} (${tv.host})",
                        mode = ConnMode.DLNA,
                        host = tv.host,
                        dlnaDevice = tv
                    )
                    tvDiag = "Found ${tv.friendlyName}"
                    renderDevices()
                    updateDiagStatus()
                }
            },
            onStatus = { msg ->
                runOnUiThread {
                    if (discovered.values.none { it.mode == ConnMode.DLNA }) {
                        tvDiag = msg
                        updateDiagStatus()
                    }
                }
            }
        )
    }

    // Guarantees port 8080 is live even if Android destroyed MainActivity while picking a photo
    private fun ensureLocalServerRunning() {
        val alive = try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", 8080), 400)
                true
            }
        } catch (_: Exception) {
            false
        }
        if (!alive && fallbackServer == null) {
            try {
                fallbackServer = LocalSignageServer(
                    context = applicationContext,
                    store = store,
                    getConnectionMeta = { mapOf("ip" to (getLocalWifiIpv4() ?: "127.0.0.1")) },
                    onStateUpdated = {},
                    onFlashAlert = { _, _ -> }
                ).apply { start() }
            } catch (_: Exception) {}
        }
    }

    // Converts oversized camera photos / HEIC / WebP into crisp 1920px baseline JPEGs for LG webOS
    private fun savePhotoAsTvFriendlyJpeg(uri: Uri, dest: File): Boolean {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false

            var sample = 1
            while ((bounds.outWidth / sample) > 3840 || (bounds.outHeight / sample) > 2160) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val rawBmp = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return false

            val maxSide = 1920
            val finalBmp = if (rawBmp.width > maxSide || rawBmp.height > maxSide) {
                val ratio = minOf(maxSide.toFloat() / rawBmp.width, maxSide.toFloat() / rawBmp.height)
                val w = (rawBmp.width * ratio).toInt().coerceAtLeast(1)
                val h = (rawBmp.height * ratio).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(rawBmp, w, h, true)
                if (scaled != rawBmp) rawBmp.recycle()
                scaled
            } else {
                rawBmp
            }

            FileOutputStream(dest).use { out ->
                finalBmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            finalBmp.recycle()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun saveUriAndCastToDlna(tv: DlnaDevice, uri: Uri, rawName: String, isVideo: Boolean) {
        bgExecutor.execute {
            try {
                val id = UUID.randomUUID().toString().substring(0, 8)
                val ext = if (isVideo) {
                    rawName.substringAfterLast('.', "mp4").replace(Regex("[^a-zA-Z0-9]"), "").ifEmpty { "mp4" }
                } else {
                    "jpg"
                }
                val finalName = "tv_${System.currentTimeMillis()}_$id.$ext"
                val dest = store.getMediaFile(finalName)

                val saved = if (!isVideo) savePhotoAsTvFriendlyJpeg(uri, dest) else false
                if (!saved) {
                    contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(dest).use { output -> input.copyTo(output) }
                    } ?: throw IllegalStateException("Could not open selected file")
                }

                val cur = store.load()
                val slide = SlideItem(id = id, filename = finalName, type = if (isVideo) "video" else "image", durationSec = 8, label = rawName)
                store.save(cur.copy(slides = cur.slides + slide))

                castStoredFileToTv(tv, finalName, isVideo, rawName)
            } catch (e: Exception) {
                runOnUiThread { toast("Cast failed: ${e.message}") }
            }
        }
    }

    private fun castGeneratedBannerToTv(
        tv: DlnaDevice,
        heading: String,
        message: String,
        bgHex: String,
        accentHex: String
    ) {
        bgExecutor.execute {
            try {
                val bmp = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.parseColor(bgHex))

                val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor(accentHex)
                    style = Paint.Style.STROKE
                    strokeWidth = 24f
                }
                canvas.drawRect(40f, 40f, 1880f, 1040f, borderPaint)

                val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor(accentHex)
                    textSize = 96f
                    isFakeBoldText = true
                    textAlign = Paint.Align.CENTER
                }
                canvas.drawText(heading, 960f, 260f, headPaint)

                val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = 110f
                    isFakeBoldText = true
                    textAlign = Paint.Align.CENTER
                }

                val words = message.split(" ")
                val lines = mutableListOf<String>()
                var current = ""
                for (w in words) {
                    val test = if (current.isEmpty()) w else "$current $w"
                    if (bodyPaint.measureText(test) > 1680f && current.isNotEmpty()) {
                        lines.add(current)
                        current = w
                    } else {
                        current = test
                    }
                }
                if (current.isNotEmpty()) lines.add(current)

                val startY = 540f - ((lines.size - 1) * 70f)
                lines.take(4).forEachIndexed { idx, line ->
                    canvas.drawText(line, 960f, startY + (idx * 140f), bodyPaint)
                }

                val filename = "banner_${System.currentTimeMillis()}.jpg"
                val file = store.getMediaFile(filename)
                FileOutputStream(file).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
                bmp.recycle()

                val cur = store.load()
                val slide = SlideItem(id = UUID.randomUUID().toString().substring(0, 8), filename = filename, type = "image", durationSec = 10, label = message)
                store.save(cur.copy(slides = cur.slides + slide))

                castStoredFileToTv(tv, filename, false, heading)
            } catch (e: Exception) {
                runOnUiThread { toast("Banner error: ${e.message}") }
            }
        }
    }

    private fun castStoredFileToTv(tv: DlnaDevice, filename: String, isVideo: Boolean, title: String) {
        bgExecutor.execute {
            ensureLocalServerRunning()
            val myIp = getMatchingLocalIpv4(tv.host) ?: getLocalWifiIpv4()
            if (myIp == null) {
                runOnUiThread { toast("Turn ON Wi-Fi or Hotspot so the Smart TV can fetch the ad") }
                return@execute
            }
            val url = "http://$myIp:8080/media/$filename"
            runOnUiThread {
                statusText.text = "Sending to ${tv.friendlyName} (wait up to 15s)...\nMedia URL: $url"
            }
            val result = dlnaCaster.castMedia(tv, url, isVideo, title)
            runOnUiThread {
                result.onSuccess { msg ->
                    statusText.text = "CASTING DIRECTLY TO SMART TV (NO APK):\n$msg\nSlide: $title"
                    toast("Displayed on ${tv.friendlyName}!")
                }.onFailure { err ->
                    statusText.text = "Smart TV cast failed: ${err.message}\nMedia URL tried: $url\nCheck LG Connect Apps ON & Mobile Data OFF."
                    toast("TV error: ${err.message}")
                }
            }
        }
    }

    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifi?.createMulticastLock("signboard_mdns")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) multicastLock?.acquire()
        } catch (_: Exception) {}
    }

    private fun scanLocalWifiSubnet() {
        val localIp = getLocalWifiIpv4()
        if (localIp == null) {
            wifiDiag = "Not connected to Wi-Fi/Hotspot"
            updateDiagStatus()
            return
        }
        val parts = localIp.split(".")
        if (parts.size != 4) return
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}."
        wifiDiag = "Scanning $prefix* (self: $localIp)"
        updateDiagStatus()

        for (i in 1..254) {
            val candidate = "$prefix$i"
            if (candidate == localIp) continue
            scanPool.execute {
                try {
                    val sock = Socket()
                    sock.connect(InetSocketAddress(candidate, 8080), 300)
                    sock.close()

                    val conn = URL("http://$candidate:8080/api/state").openConnection() as HttpURLConnection
                    conn.connectTimeout = 1500
                    conn.readTimeout = 1500
                    if (conn.responseCode in 200..299) {
                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                        if (body.contains("\"state\"")) {
                            runOnUiThread {
                                val key = "wifi_$candidate:8080"
                                discovered[key] = DiscoveredDisplay(
                                    key = key,
                                    label = "[Same Wi-Fi] SignBoard ($candidate)",
                                    mode = ConnMode.WIFI,
                                    host = candidate,
                                    port = 8080
                                )
                                wifiDiag = "Found Display at $candidate"
                                renderDevices()
                                updateDiagStatus()
                            }
                        }
                    }
                    conn.disconnect()
                } catch (_: Exception) {}
            }
        }
    }

    // Matches Phone 1's IPv4 to the exact same subnet as the TV (prevents cellular/VPN IP mismatch)
    private fun getMatchingLocalIpv4(targetHost: String): String? {
        val targetParts = targetHost.split(".")
        if (targetParts.size != 4) return null
        val prefix = "${targetParts[0]}.${targetParts[1]}.${targetParts[2]}."
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith(prefix)) return ip
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun getLocalWifiIpv4(): String? {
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

    private fun startNsdDiscovery() {
        stopNsdDiscovery()
        try {
            nsdManager = getSystemService(Context.NSD_SERVICE) as? NsdManager
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}
                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (serviceInfo.serviceType.contains("_signboard")) enqueueNsdResolve(serviceInfo)
                }
                override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            nsdDiscoveryListener = listener
            nsdManager?.discoverServices(MainActivity.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {}
    }

    @Synchronized
    private fun enqueueNsdResolve(info: NsdServiceInfo) {
        nsdResolveQueue.addLast(info)
        if (!isResolvingNsd) resolveNextNsd()
    }

    @Suppress("DEPRECATION")
    @Synchronized
    private fun resolveNextNsd() {
        val next = nsdResolveQueue.pollFirst() ?: run {
            isResolvingNsd = false
            return
        }
        isResolvingNsd = true
        try {
            nsdManager?.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    resolveNextNsd()
                }
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val ip = serviceInfo.host?.hostAddress
                    val port = serviceInfo.port
                    if (!ip.isNullOrEmpty()) {
                        runOnUiThread {
                            val key = "wifi_$ip:$port"
                            discovered[key] = DiscoveredDisplay(
                                key = key,
                                label = "[Same Wi-Fi] ${serviceInfo.serviceName} ($ip)",
                                mode = ConnMode.WIFI,
                                host = ip,
                                port = port
                            )
                            wifiDiag = "Found ${serviceInfo.serviceName}"
                            renderDevices()
                            updateDiagStatus()
                        }
                    }
                    resolveNextNsd()
                }
            })
        } catch (_: Exception) {
            isResolvingNsd = false
        }
    }

    private fun stopNsdDiscovery() {
        try {
            nsdDiscoveryListener?.let { nsdManager?.stopServiceDiscovery(it) }
        } catch (_: Exception) {
        } finally {
            nsdDiscoveryListener = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan() {
        stopBleScan()
        try {
            val mgr = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = mgr?.adapter
            if (adapter == null) {
                bleDiag = "No Bluetooth hardware"
                updateDiagStatus()
                return
            }
            if (!adapter.isEnabled) {
                bleDiag = "Bluetooth is OFF"
                updateDiagStatus()
                return
            }
            bleScanner = adapter.bluetoothLeScanner ?: return
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            bleScanner?.startScan(emptyList(), settings, bleScanCallback)
            bleScanning = true
            bleDiag = "Scanning Bluetooth LE..."
            updateDiagStatus()
        } catch (_: SecurityException) {
            bleDiag = "Missing Bluetooth permission"
            updateDiagStatus()
        } catch (e: Exception) {
            bleDiag = "BLE error: ${e.message}"
            updateDiagStatus()
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        try {
            if (bleScanning) bleScanner?.stopScan(bleScanCallback)
        } catch (_: Exception) {
        } finally {
            bleScanning = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToItem(item: DiscoveredDisplay) {
        stopDlnaLoop()
        activeDisplayLabel = item.label
        when (item.mode) {
            ConnMode.DLNA -> {
                activeMode = ConnMode.DLNA
                activeDlnaDevice = item.dlnaDevice
                statusText.text = "CONNECTED TO SMART TV (NO APK / NO BROWSER):\n${item.dlnaDevice?.friendlyName}\nTap Send Photo, Send Video, or Display Sales Board!"
                toast("Selected ${item.dlnaDevice?.friendlyName}!")
            }
            ConnMode.WIFI -> connectWifiUrl("http://${item.host}:${item.port}", item.label)
            ConnMode.AIRLINK -> engine.connectToDisplay(item.endpointId)
            ConnMode.BLE -> {
                stopBleScan()
                bleGatt?.close()
                statusText.text = "Connecting over Bluetooth to ${item.label}..."
                item.bleDevice?.connectGatt(this, false, bleGattCallback, BluetoothDevice.TRANSPORT_LE)
            }
            ConnMode.NONE -> {}
        }
    }

    private fun connectWifiUrl(baseUrl: String, label: String) {
        statusText.text = "Testing Wi-Fi connection to $baseUrl..."
        bgExecutor.execute {
            try {
                val conn = URL("$baseUrl/api/state").openConnection() as HttpURLConnection
                conn.connectTimeout = 4000
                conn.readTimeout = 4000
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..299) {
                    activeMode = ConnMode.WIFI
                    activeWifiBaseUrl = baseUrl
                    activeDisplayLabel = label
                    runOnUiThread {
                        statusText.text = "CONNECTED (Wi-Fi): $label"
                        toast("Connected over Wi-Fi!")
                    }
                } else {
                    runOnUiThread { statusText.text = "Display replied HTTP $code" }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusText.text = "Wi-Fi connect failed: ${e.message}"
                }
            }
        }
    }

    private fun sendAction(
        airAndBleCmd: JSONObject,
        wifiPath: String,
        wifiJson: JSONObject,
        successMsg: String
    ) {
        when (activeMode) {
            ConnMode.AIRLINK -> {
                val ep = activeEndpointId ?: return needConnect()
                engine.sendCommand(ep, airAndBleCmd)
                toast(successMsg)
            }
            ConnMode.BLE -> {
                if (writeBleJson(airAndBleCmd)) toast(successMsg)
                else toast("Bluetooth write failed. Reconnect and try again.")
            }
            ConnMode.WIFI -> {
                val base = activeWifiBaseUrl ?: return needConnect()
                if (wifiPath.isEmpty()) return
                sendWifiJson("$base$wifiPath", wifiJson, successMsg)
            }
            ConnMode.DLNA, ConnMode.NONE -> needConnect()
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun writeBleJson(json: JSONObject): Boolean {
        val gatt = bleGatt ?: return false
        val ch = bleCmdChar ?: return false
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(ch, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            } else {
                ch.value = bytes
                gatt.writeCharacteristic(ch)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun sendWifiJson(fullUrl: String, json: JSONObject, successMsg: String) {
        bgExecutor.execute {
            try {
                val bytes = json.toString().toByteArray(Charsets.UTF_8)
                val conn = URL(fullUrl).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 5000
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(bytes) }
                val ok = conn.responseCode in 200..299
                conn.disconnect()
                runOnUiThread { toast(if (ok) successMsg else "Display returned error") }
            } catch (e: Exception) {
                runOnUiThread { toast("Wi-Fi error: ${e.message}") }
            }
        }
    }

    private fun sendWifiMedia(baseUrl: String, uri: Uri, filename: String, isVideo: Boolean) {
        bgExecutor.execute {
            val tmpFile = File(cacheDir, "upload_${System.currentTimeMillis()}.tmp")
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmpFile).use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("Cannot read selected file")

                val conn = URL("$baseUrl/api/upload").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 10_000
                conn.readTimeout = 60_000
                conn.setFixedLengthStreamingMode(tmpFile.length())
                conn.setRequestProperty("X-Filename", filename)
                conn.setRequestProperty("X-Type", if (isVideo) "video" else "image")
                conn.setRequestProperty("X-Duration", "8")
                conn.setRequestProperty("X-Label", filename)

                tmpFile.inputStream().use { input ->
                    conn.outputStream.use { output -> input.copyTo(output) }
                }
                val ok = conn.responseCode in 200..299
                conn.disconnect()
                runOnUiThread {
                    toast(if (ok) "Displayed $filename on board!" else "Upload failed")
                }
            } catch (e: Exception) {
                runOnUiThread { toast("Wi-Fi upload failed: ${e.message}") }
            } finally {
                if (tmpFile.exists()) tmpFile.delete()
            }
        }
    }

    private fun renderDevices() {
        deviceList.removeAllViews()
        if (discovered.isEmpty()) {
            val hint = TextView(this).apply {
                text = "Searching Smart TVs & SignBoard Displays..."
                setTextColor(0xFF94A3B8.toInt())
                textSize = 12f
            }
            deviceList.addView(hint)
            return
        }
        discovered.values.forEach { item ->
            val btn = Button(this).apply {
                text = item.label
                setOnClickListener { connectToItem(item) }
            }
            deviceList.addView(btn)
        }
    }

    private fun needConnect() {
        toast("Tap a discovered Smart TV or SignBoard Display first")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun queryFilename(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) return cursor.getString(idx)
        }
        return null
    }

    @SuppressLint("MissingPermission")
    override fun onDestroy() {
        super.onDestroy()
        stopDlnaLoop()
        dlnaCaster.shutdown()
        fallbackServer?.stop()
        stopNsdDiscovery()
        stopBleScan()
        bleGatt?.close()
        engine.stopAll()
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {}
        bgExecutor.shutdownNow()
        scanPool.shutdownNow()
    }
}
