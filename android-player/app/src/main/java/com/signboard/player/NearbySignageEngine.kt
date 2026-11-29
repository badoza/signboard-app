package com.signboard.player

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class NearbySignageEngine(
    private val context: Context,
    private val store: PlaylistStore? = null
) {
    companion object {
        const val SERVICE_ID = "com.signboard.airlink.v1"
        private val STRATEGY = Strategy.P2P_STAR
    }

    private val client: ConnectionsClient = Nearby.getConnectionsClient(context)
    private val connectedEndpoints = ConcurrentHashMap.newKeySet<String>()
    private val incomingFilePayloads = ConcurrentHashMap<Long, Payload>()
    private val incomingFileMeta = ConcurrentHashMap<Long, JSONObject>()
    private val completedFilePayloads = ConcurrentHashMap.newKeySet<Long>()
    private val endpointNames = ConcurrentHashMap<String, String>()

    var onStatus: ((String) -> Unit)? = null
    var onEndpointFound: ((endpointId: String, name: String) -> Unit)? = null
    var onEndpointLost: ((endpointId: String) -> Unit)? = null
    var onConnected: ((endpointId: String, name: String) -> Unit)? = null
    var onDisconnected: ((endpointId: String) -> Unit)? = null
    var onCommandReceived: ((JSONObject) -> Unit)? = null
    var onSlideReceived: ((SlideItem) -> Unit)? = null

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            when (payload.type) {
                Payload.Type.BYTES -> {
                    val raw = payload.asBytes()?.toString(Charsets.UTF_8) ?: return
                    try {
                        val json = JSONObject(raw)
                        if (json.optString("cmd") == "file_meta") {
                            val pid = json.optLong("payloadId", -1L)
                            if (pid != -1L) {
                                incomingFileMeta[pid] = json
                                tryFinalizeFile(pid)
                            }
                        } else {
                            onCommandReceived?.invoke(json)
                        }
                    } catch (_: Exception) {}
                }
                Payload.Type.FILE -> {
                    incomingFilePayloads[payload.id] = payload
                }
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            when (update.status) {
                PayloadTransferUpdate.Status.SUCCESS -> {
                    if (incomingFilePayloads.containsKey(update.payloadId)) {
                        completedFilePayloads.add(update.payloadId)
                        tryFinalizeFile(update.payloadId)
                    }
                }
                PayloadTransferUpdate.Status.FAILURE,
                PayloadTransferUpdate.Status.CANCELED -> {
                    incomingFilePayloads.remove(update.payloadId)
                    incomingFileMeta.remove(update.payloadId)
                    completedFilePayloads.remove(update.payloadId)
                }
            }
        }
    }

    @Synchronized
    private fun tryFinalizeFile(payloadId: Long) {
        val localStore = store ?: return
        if (!completedFilePayloads.contains(payloadId)) return
        val filePayload = incomingFilePayloads[payloadId] ?: return
        val meta = incomingFileMeta[payloadId] ?: return

        val pfd = filePayload.asFile()?.asParcelFileDescriptor() ?: return
        completedFilePayloads.remove(payloadId)
        incomingFilePayloads.remove(payloadId)
        incomingFileMeta.remove(payloadId)

        val rawName = meta.optString("filename", "airlink_ad.jpg")
        val type = if (meta.optString("type") == "video") "video" else "image"
        val durationSec = meta.optInt("durationSec", 8).coerceIn(2, 300)
        val label = meta.optString("label", rawName)

        val ext = rawName.substringAfterLast('.', if (type == "video") "mp4" else "jpg")
            .replace(Regex("[^a-zA-Z0-9]"), "")
            .ifEmpty { if (type == "video") "mp4" else "jpg" }
        val id = UUID.randomUUID().toString().substring(0, 8)
        val finalName = "air_${System.currentTimeMillis()}_$id.$ext"
        val destFile = localStore.getMediaFile(finalName)
        val tmpFile = File(destFile.parentFile, "$finalName.part")

        try {
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                FileOutputStream(tmpFile).use { output -> input.copyTo(output) }
            }
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
            val slide = SlideItem(
                id = id,
                filename = finalName,
                type = type,
                durationSec = durationSec,
                label = label
            )
            onSlideReceived?.invoke(slide)
        } catch (e: Exception) {
            onStatus?.invoke("AirLink save error: ${e.message}")
        }
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            endpointNames[endpointId] = info.endpointName
            client.acceptConnection(endpointId, payloadCallback)
            onStatus?.invoke("Pairing with ${info.endpointName}...")
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            if (result.status.statusCode == ConnectionsStatusCodes.STATUS_OK) {
                connectedEndpoints.add(endpointId)
                val name = endpointNames[endpointId] ?: "Display"
                onStatus?.invoke("AirLink Connected: $name (Direct Offline)")
                onConnected?.invoke(endpointId, name)
            } else {
                onStatus?.invoke("AirLink connect error (${result.status.statusCode})")
            }
        }

        override fun onDisconnected(endpointId: String) {
            connectedEndpoints.remove(endpointId)
            onDisconnected?.invoke(endpointId)
            onStatus?.invoke("AirLink Disconnected")
        }
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            endpointNames[endpointId] = info.endpointName
            onEndpointFound?.invoke(endpointId, info.endpointName)
        }

        override fun onEndpointLost(endpointId: String) {
            onEndpointLost?.invoke(endpointId)
        }
    }

    fun startAdvertising(displayName: String = "SignBoard-${Build.MODEL}") {
        client.stopAdvertising()
        val options = AdvertisingOptions.Builder().setStrategy(STRATEGY).build()
        client.startAdvertising(displayName, SERVICE_ID, connectionLifecycleCallback, options)
            .addOnSuccessListener { onStatus?.invoke("AirLink Ready (Direct BT + Wi-Fi)") }
            .addOnFailureListener { onStatus?.invoke("AirLink Adv error: ${it.message}") }
    }

    fun startDiscovery() {
        // Always stop previous scan first to avoid STATUS_ALREADY_DISCOVERING (8002)
        client.stopDiscovery()
        val options = DiscoveryOptions.Builder().setStrategy(STRATEGY).build()
        client.startDiscovery(SERVICE_ID, discoveryCallback, options)
            .addOnSuccessListener { onStatus?.invoke("AirLink scanning (BT + Wi-Fi Direct)...") }
            .addOnFailureListener { onStatus?.invoke("AirLink scan note: ${it.message}") }
    }

    fun connectToDisplay(endpointId: String, controllerName: String = "Phone-${Build.MODEL}") {
        client.stopDiscovery()
        client.requestConnection(controllerName, endpointId, connectionLifecycleCallback)
            .addOnSuccessListener { onStatus?.invoke("Connecting directly via AirLink...") }
            .addOnFailureListener { onStatus?.invoke("AirLink connect failed: ${it.message}") }
    }

    fun sendCommand(endpointId: String, json: JSONObject) {
        val payload = Payload.fromBytes(json.toString().toByteArray(Charsets.UTF_8))
        client.sendPayload(endpointId, payload)
    }

    fun sendMediaUri(
        endpointId: String,
        uri: Uri,
        filename: String,
        isVideo: Boolean,
        durationSec: Int,
        label: String
    ): Boolean {
        return try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return false
            val filePayload = Payload.fromFile(pfd)
            val meta = JSONObject().apply {
                put("cmd", "file_meta")
                put("payloadId", filePayload.id)
                put("filename", filename)
                put("type", if (isVideo) "video" else "image")
                put("durationSec", durationSec)
                put("label", label)
            }
            client.sendPayload(endpointId, Payload.fromBytes(meta.toString().toByteArray(Charsets.UTF_8)))
            client.sendPayload(endpointId, filePayload)
            true
        } catch (e: Exception) {
            onStatus?.invoke("Send failed: ${e.message}")
            false
        }
    }

    fun stopAll() {
        client.stopAdvertising()
        client.stopDiscovery()
        client.stopAllEndpoints()
        connectedEndpoints.clear()
    }
}
