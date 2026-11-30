package com.signboard.player

import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

data class DlnaDevice(
    val udn: String,
    val friendlyName: String,
    val controlUrl: String,
    val host: String
)

class DlnaSmartTvCaster {

    private val executor = Executors.newCachedThreadPool()
    private val seenLocations = ConcurrentHashMap.newKeySet<String>()

    fun discover(
        onDeviceFound: (DlnaDevice) -> Unit,
        onStatus: (String) -> Unit
    ) {
        seenLocations.clear()
        executor.execute {
            val targets = listOf(
                "urn:schemas-upnp-org:service:AVTransport:1",
                "urn:schemas-upnp-org:device:MediaRenderer:1"
            )
            var foundCount = 0
            try {
                DatagramSocket().use { socket ->
                    socket.soTimeout = 3500
                    val group = InetAddress.getByName("239.255.255.250")

                    for (st in targets) {
                        val req = (
                            "M-SEARCH * HTTP/1.1\r\n" +
                                "HOST: 239.255.255.250:1900\r\n" +
                                "MAN: \"ssdp:discover\"\r\n" +
                                "MX: 2\r\n" +
                                "ST: $st\r\n\r\n"
                            ).toByteArray(Charsets.UTF_8)
                        socket.send(DatagramPacket(req, req.size, group, 1900))
                    }

                    val endTime = System.currentTimeMillis() + 4500L
                    val buf = ByteArray(4096)
                    while (System.currentTimeMillis() < endTime) {
                        try {
                            val packet = DatagramPacket(buf, buf.size)
                            socket.receive(packet)
                            val resp = String(packet.data, 0, packet.length, Charsets.UTF_8)
                            val location = extractHeader(resp, "LOCATION") ?: continue
                            if (seenLocations.add(location)) {
                                executor.execute {
                                    val device = fetchDeviceDescription(location)
                                    if (device != null) {
                                        foundCount++
                                        onDeviceFound(device)
                                    }
                                }
                            }
                        } catch (_: Exception) {
                            break
                        }
                    }
                }
                if (foundCount == 0) {
                    onStatus("Smart TV scan done (enable LG Connect Apps & use same Wi-Fi)")
                }
            } catch (e: Exception) {
                onStatus("Smart TV scan error: ${e.message}")
            }
        }
    }

    fun castMedia(
        device: DlnaDevice,
        mediaUrl: String,
        isVideo: Boolean,
        title: String
    ): Result<String> {
        return try {
            val mime = guessMime(mediaUrl, isVideo)
            val upnpClass = if (isVideo) "object.item.videoItem.movie" else "object.item.imageItem.photo"
            val protocolInfo = if (isVideo) {
                "http-get:*:$mime:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
            } else {
                "http-get:*:$mime:DLNA.ORG_PN=JPEG_LRG;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00f00000000000000000000000000000"
            }

            val didl = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="0" parentID="-1" restricted="1"><dc:title>${escapeXml(title)}</dc:title><upnp:class>$upnpClass</upnp:class><res protocolInfo="$protocolInfo">${escapeXml(mediaUrl)}</res></item></DIDL-Lite>"""

            val setUriBody = """<u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><CurrentURI>${escapeXml(mediaUrl)}</CurrentURI><CurrentURIMetaData>${escapeXml(didl)}</CurrentURIMetaData></u:SetAVTransportURI>"""

            val (setCode, setErr) = sendSoap(device.controlUrl, "SetAVTransportURI", setUriBody)
            if (setCode !in 200..299) {
                return Result.failure(IllegalStateException("SetAVTransportURI HTTP $setCode $setErr"))
            }

            // Give LG webOS a brief moment to prepare the renderer before Play
            runCatching { Thread.sleep(350L) }

            val playBody = """<u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play>"""
            val (playCode, playErr) = sendSoap(device.controlUrl, "Play", playBody)
            if (playCode !in 200..299 && isVideo) {
                return Result.failure(IllegalStateException("Play HTTP $playCode $playErr"))
            }

            Result.success("Playing on ${device.friendlyName}")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun sendSoap(controlUrl: String, action: String, innerXml: String): Pair<Int, String> {
        val envelope = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>$innerXml</s:Body></s:Envelope>"""
        val bytes = envelope.toByteArray(Charsets.UTF_8)
        val conn = URL(controlUrl).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        // LG webOS cold-starts its Photo & Video app and fetches the image before replying
        conn.connectTimeout = 10_000
        conn.readTimeout = 25_000
        conn.setFixedLengthStreamingMode(bytes.size)
        conn.setRequestProperty("Connection", "close")
        conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        conn.setRequestProperty("SOAPAction", "\"urn:schemas-upnp-org:service:AVTransport:1#$action\"")
        conn.outputStream.use { it.write(bytes) }
        val code = conn.responseCode
        val errText = if (code !in 200..299) {
            runCatching {
                conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(120) ?: ""
            }.getOrDefault("")
        } else {
            ""
        }
        conn.disconnect()
        return Pair(code, errText)
    }

    private fun fetchDeviceDescription(locationUrl: String): DlnaDevice? {
        return try {
            val conn = URL(locationUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.setRequestProperty("Connection", "close")
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return null
            }
            val xml = conn.inputStream.readBytes()
            conn.disconnect()

            val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
            val doc = dbf.newDocumentBuilder().parse(ByteArrayInputStream(xml))

            val friendlyName = doc.getElementsByTagName("friendlyName")
                .let { if (it.length > 0) it.item(0).textContent.trim() else "Smart TV" }
            val udn = doc.getElementsByTagName("UDN")
                .let { if (it.length > 0) it.item(0).textContent.trim() else locationUrl }

            val services = doc.getElementsByTagName("service")
            var avControlPath: String? = null
            for (i in 0 until services.length) {
                val el = services.item(i) as? Element ?: continue
                val sType = el.getElementsByTagName("serviceType")
                    .let { if (it.length > 0) it.item(0).textContent.trim() else "" }
                if (sType.contains("AVTransport", ignoreCase = true)) {
                    avControlPath = el.getElementsByTagName("controlURL")
                        .let { if (it.length > 0) it.item(0).textContent.trim() else null }
                    break
                }
            }

            if (avControlPath.isNullOrEmpty()) return null
            val base = URL(locationUrl)
            val resolvedControlUrl = URL(base, avControlPath).toString()
            DlnaDevice(
                udn = udn,
                friendlyName = friendlyName,
                controlUrl = resolvedControlUrl,
                host = base.host
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun extractHeader(raw: String, name: String): String? {
        val prefix = "$name:"
        for (line in raw.lines()) {
            if (line.trimStart().startsWith(prefix, ignoreCase = true)) {
                return line.substringAfter(":").trim()
            }
        }
        return null
    }

    private fun guessMime(url: String, isVideo: Boolean): String {
        val ext = url.substringAfterLast('.').lowercase()
        return when {
            ext == "png" -> "image/png"
            ext == "webp" -> "image/webp"
            ext == "mp4" -> "video/mp4"
            ext == "webm" -> "video/webm"
            isVideo -> "video/mp4"
            else -> "image/jpeg"
        }
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    fun shutdown() {
        executor.shutdownNow()
    }
}
