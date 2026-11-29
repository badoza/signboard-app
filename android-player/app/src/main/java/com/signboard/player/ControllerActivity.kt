package com.signboard.player

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

class ControllerActivity : AppCompatActivity() {

    private lateinit var engine: NearbySignageEngine
    private lateinit var statusText: TextView
    private lateinit var deviceList: LinearLayout
    private lateinit var inputMsg: EditText

    private val discovered = linkedMapOf<String, String>()
    private var connectedEndpointId: String? = null
    private var pickingVideo = false

    private val mediaPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        val ep = connectedEndpointId
        if (uri == null || ep == null) return@registerForActivityResult
        val name = queryFilename(uri) ?: if (pickingVideo) "video.mp4" else "photo.jpg"
        val ok = engine.sendMediaUri(ep, uri, name, pickingVideo, 8, name)
        Toast.makeText(
            this,
            if (ok) "Pushing $name directly offline..." else "Failed to read file",
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_controller)

        statusText = findViewById(R.id.ctrlStatus)
        deviceList = findViewById(R.id.deviceListContainer)
        inputMsg = findViewById(R.id.inputLiveMsg)

        engine = NearbySignageEngine(this)
        engine.onStatus = { msg -> runOnUiThread { statusText.text = msg } }
        engine.onEndpointFound = { id, name ->
            runOnUiThread {
                discovered[id] = name
                renderDevices()
            }
        }
        engine.onEndpointLost = { id ->
            runOnUiThread {
                discovered.remove(id)
                renderDevices()
            }
        }
        engine.onConnected = { id, name ->
            runOnUiThread {
                connectedEndpointId = id
                statusText.text = "CONNECTED OFFLINE TO: $name"
                Toast.makeText(this, "Connected to $name!", Toast.LENGTH_SHORT).show()
            }
        }
        engine.onDisconnected = { id ->
            runOnUiThread {
                if (connectedEndpointId == id) connectedEndpointId = null
                statusText.text = "Disconnected. Tap Scan to reconnect."
            }
        }

        findViewById<Button>(R.id.btnScan).setOnClickListener {
            discovered.clear()
            renderDevices()
            engine.startDiscovery()
        }

        findViewById<Button>(R.id.btnPickPhoto).setOnClickListener {
            if (connectedEndpointId == null) {
                needConnect()
                return@setOnClickListener
            }
            pickingVideo = false
            mediaPicker.launch("image/*")
        }

        findViewById<Button>(R.id.btnPickVideo).setOnClickListener {
            if (connectedEndpointId == null) {
                needConnect()
                return@setOnClickListener
            }
            pickingVideo = true
            mediaPicker.launch("video/*")
        }

        findViewById<Button>(R.id.btnSendTicker).setOnClickListener {
            val ep = connectedEndpointId
            if (ep == null) {
                needConnect()
                return@setOnClickListener
            }
            val text = inputMsg.text.toString().trim()
            val cmd = JSONObject().apply {
                put("cmd", "ticker")
                put("enabled", text.isNotEmpty())
                put("text", text)
                put("bg", "#B91C1C")
                put("fg", "#FFFFFF")
            }
            engine.sendCommand(ep, cmd)
            Toast.makeText(this, "Ticker updated offline!", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnSendAlert).setOnClickListener {
            val ep = connectedEndpointId
            if (ep == null) {
                needConnect()
                return@setOnClickListener
            }
            val text = inputMsg.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            val cmd = JSONObject().apply {
                put("cmd", "alert")
                put("text", text)
                put("seconds", 15)
            }
            engine.sendCommand(ep, cmd)
            Toast.makeText(this, "Flash Alert Sent!", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnClearSlides).setOnClickListener {
            val ep = connectedEndpointId
            if (ep == null) {
                needConnect()
                return@setOnClickListener
            }
            engine.sendCommand(ep, JSONObject().put("cmd", "clear_slides"))
            Toast.makeText(this, "Cleared display slides", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderDevices() {
        deviceList.removeAllViews()
        discovered.forEach { (id, name) ->
            val btn = Button(this).apply {
                text = "Tap to Connect: $name"
                setOnClickListener { engine.connectToDisplay(id) }
            }
            deviceList.addView(btn)
        }
    }

    private fun needConnect() {
        Toast.makeText(this, "Scan and connect to a nearby display first", Toast.LENGTH_SHORT).show()
    }

    private fun queryFilename(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) return cursor.getString(idx)
        }
        return null
    }

    override fun onDestroy() {
        super.onDestroy()
        engine.stopAll()
    }
}
