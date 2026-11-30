package com.signboard.player

import android.content.Context
import com.google.gson.Gson
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID

class LocalSignageServer(
    private val context: Context,
    private val store: PlaylistStore,
    private val getConnectionMeta: () -> Map<String, String>,
    private val onStateUpdated: (SignageState) -> Unit,
    private val onFlashAlert: (String, Int) -> Unit,
    port: Int = 8080
) : NanoHTTPD(port) {

    private val gson = Gson()
    @Volatile private var lastAlertId: Long = 0L
    @Volatile private var lastAlertText: String = ""
    @Volatile private var lastAlertSec: Int = 15

    override fun serve(session: IHTTPSession): Response {
        if (session.method == Method.OPTIONS) {
            return withCors(newFixedLengthResponse(Response.Status.OK, "text/plain", ""))
        }

        val uri = session.uri ?: "/"

        return try {
            val response = when {
                session.method == Method.GET && (uri == "/" || uri == "/index.html") -> {
                    val html = context.assets.open("controller.html").bufferedReader().use { it.readText() }
                    newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
                }

                session.method == Method.GET && (uri == "/screen" || uri == "/screen.html") -> {
                    val html = context.assets.open("screen.html").bufferedReader().use { it.readText() }
                    newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
                }

                session.method == Method.GET && uri == "/api/state" -> {
                    val payload = mapOf(
                        "state" to store.load(),
                        "meta" to getConnectionMeta(),
                        "alert" to mapOf(
                            "id" to lastAlertId,
                            "text" to lastAlertText,
                            "seconds" to lastAlertSec
                        )
                    )
                    jsonOk(gson.toJson(payload))
                }

                (session.method == Method.GET || session.method == Method.HEAD) && uri.startsWith("/media/") -> {
                    serveMediaFile(session, uri.removePrefix("/media/"))
                }

                session.method == Method.POST && uri == "/api/upload" -> handleBinaryUpload(session)
                session.method == Method.POST && uri == "/api/ticker" -> handleTicker(session)
                session.method == Method.POST && uri == "/api/alert" -> handleAlert(session)
                session.method == Method.POST && uri == "/api/reorder" -> handleReorder(session)
                session.method == Method.POST && uri == "/api/rotate" -> handleRotate(session)
                session.method == Method.POST && uri == "/api/cloud" -> handleCloudUrl(session)
                session.method == Method.POST && uri == "/api/clear" -> handleClearSlides()
                session.method == Method.DELETE && uri == "/api/slide" -> handleDeleteSlide(session)

                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", """{"error":"Not Found"}""")
            }
            withCors(response)
        } catch (e: Exception) {
            withCors(
                newFixedLengthResponse(
                    Response.Status.INTERNAL_ERROR,
                    "application/json",
                    """{"error":${gson.toJson(e.message ?: "Server error")}}"""
                )
            )
        }
    }

    private fun serveMediaFile(session: IHTTPSession, filename: String): Response {
        val file = store.getMediaFile(filename)
        if (!file.exists()) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
        }

        val mime = guessMime(file.name)
        val fileLen = file.length()
        val isImage = mime.startsWith("image/")
        val transferMode = if (isImage) "Interactive" else "Streaming"
        val dlnaFeatures = if (isImage) {
            "DLNA.ORG_PN=JPEG_LRG;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00f00000000000000000000000000000"
        } else {
            "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        }

        if (session.method == Method.HEAD) {
            return newFixedLengthResponse(Response.Status.OK, mime, "").apply {
                addHeader("Content-Length", fileLen.toString())
                addHeader("Accept-Ranges", "bytes")
                addHeader("transferMode.dlna.org", transferMode)
                addHeader("contentFeatures.dlna.org", dlnaFeatures)
                addHeader("Connection", "close")
            }
        }

        val rangeHeader = session.headers["range"]
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val rangeSpec = rangeHeader.removePrefix("bytes=").substringBefore(",")
            val start = rangeSpec.substringBefore("-").toLongOrNull() ?: 0L
            val end = rangeSpec.substringAfter("-", "").toLongOrNull()?.coerceAtMost(fileLen - 1) ?: (fileLen - 1)
            if (start in 0..end && end < fileLen) {
                val len = end - start + 1
                val fis = FileInputStream(file)
                fis.skip(start)
                return newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mime, fis, len).apply {
                    addHeader("Accept-Ranges", "bytes")
                    addHeader("Content-Range", "bytes $start-$end/$fileLen")
                    addHeader("transferMode.dlna.org", transferMode)
                    addHeader("contentFeatures.dlna.org", dlnaFeatures)
                    addHeader("Connection", "close")
                }
            }
        }

        return newFixedLengthResponse(Response.Status.OK, mime, FileInputStream(file), fileLen).apply {
            addHeader("Accept-Ranges", "bytes")
            addHeader("transferMode.dlna.org", transferMode)
            addHeader("contentFeatures.dlna.org", dlnaFeatures)
            addHeader("Connection", "close")
        }
    }

    private fun handleBinaryUpload(session: IHTTPSession): Response {
        val contentLength = session.headers["content-length"]?.toLongOrNull() ?: 0L
        if (contentLength <= 0L) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", """{"error":"Empty file"}""")
        }

        val rawName = session.headers["x-filename"] ?: "slide_${System.currentTimeMillis()}.jpg"
        val type = if ((session.headers["x-type"] ?: "image").lowercase() == "video") "video" else "image"
        val duration = (session.headers["x-duration"]?.toIntOrNull() ?: 8).coerceIn(2, 300)
        val label = session.headers["x-label"] ?: ""

        val ext = rawName.substringAfterLast('.', if (type == "video") "mp4" else "jpg")
            .replace(Regex("[^a-zA-Z0-9]"), "")
            .ifEmpty { if (type == "video") "mp4" else "jpg" }
        val id = UUID.randomUUID().toString().substring(0, 8)
        val finalName = "ad_${System.currentTimeMillis()}_$id.$ext"
        val destFile = store.getMediaFile(finalName)
        val tmpFile = File(destFile.parentFile, "$finalName.part")

        val input = session.inputStream
        FileOutputStream(tmpFile).use { out ->
            val buffer = ByteArray(8192)
            var remaining = contentLength
            while (remaining > 0) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read == -1) break
                out.write(buffer, 0, read)
                remaining -= read
            }
        }
        if (!tmpFile.renameTo(destFile)) {
            tmpFile.copyTo(destFile, overwrite = true)
            tmpFile.delete()
        }

        val current = store.load()
        val newSlide = SlideItem(id = id, filename = finalName, type = type, durationSec = duration, label = label)
        val updated = current.copy(slides = current.slides + newSlide)
        store.save(updated)
        onStateUpdated(updated)

        return jsonOk(gson.toJson(mapOf("ok" to true, "slide" to newSlide, "state" to updated)))
    }

    private fun handleTicker(session: IHTTPSession): Response {
        val json = JSONObject(readSmallBody(session))
        val current = store.load()
        val ticker = TickerConfig(
            enabled = json.optBoolean("enabled", true),
            text = json.optString("text", current.ticker.text),
            bgColor = json.optString("bgColor", current.ticker.bgColor),
            textColor = json.optString("textColor", current.ticker.textColor)
        )
        val updated = current.copy(ticker = ticker)
        store.save(updated)
        onStateUpdated(updated)
        return jsonOk(gson.toJson(mapOf("ok" to true, "state" to updated)))
    }

    private fun handleAlert(session: IHTTPSession): Response {
        val json = JSONObject(readSmallBody(session))
        val text = json.optString("text", "").trim()
        val seconds = json.optInt("seconds", 15).coerceIn(3, 120)
        if (text.isNotEmpty()) {
            lastAlertId = System.currentTimeMillis()
            lastAlertText = text
            lastAlertSec = seconds
            onFlashAlert(text, seconds)
        }
        return jsonOk("""{"ok":true}""")
    }

    private fun handleReorder(session: IHTTPSession): Response {
        val body = readSmallBody(session)
        val incoming = gson.fromJson(body, SignageState::class.java)
        val current = store.load()
        val updated = current.copy(slides = incoming?.slides ?: current.slides)
        store.save(updated)
        onStateUpdated(updated)
        return jsonOk(gson.toJson(mapOf("ok" to true, "state" to updated)))
    }

    private fun handleRotate(session: IHTTPSession): Response {
        val json = JSONObject(readSmallBody(session))
        val deg = json.optInt("rotation", 0)
        val validDeg = if (deg in listOf(0, 90, 180, 270)) deg else 0
        val current = store.load()
        val updated = current.copy(rotation = validDeg)
        store.save(updated)
        onStateUpdated(updated)
        return jsonOk(gson.toJson(mapOf("ok" to true, "state" to updated)))
    }

    private fun handleCloudUrl(session: IHTTPSession): Response {
        val json = JSONObject(readSmallBody(session))
        val url = json.optString("cloudUrl", "").trim()
        val current = store.load()
        val updated = current.copy(cloudUrl = url)
        store.save(updated)
        onStateUpdated(updated)
        return jsonOk(gson.toJson(mapOf("ok" to true, "state" to updated)))
    }

    private fun handleClearSlides(): Response {
        val current = store.load()
        current.slides.forEach { store.deleteMediaFile(it.filename) }
        val updated = current.copy(slides = emptyList())
        store.save(updated)
        onStateUpdated(updated)
        return jsonOk(gson.toJson(mapOf("ok" to true, "state" to updated)))
    }

    private fun handleDeleteSlide(session: IHTTPSession): Response {
        val id = session.parameters["id"]?.firstOrNull() ?: return newFixedLengthResponse(
            Response.Status.BAD_REQUEST, "application/json", """{"error":"Missing id"}"""
        )
        val current = store.load()
        val target = current.slides.find { it.id == id }
        val updated = current.copy(slides = current.slides.filterNot { it.id == id })
        store.save(updated)
        if (target != null) store.deleteMediaFile(target.filename)
        onStateUpdated(updated)
        return jsonOk(gson.toJson(mapOf("ok" to true, "state" to updated)))
    }

    private fun readSmallBody(session: IHTTPSession): String {
        val length = (session.headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 1_048_576)
        if (length == 0) return "{}"
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = session.inputStream.read(buf, offset, length - offset)
            if (read == -1) break
            offset += read
        }
        return String(buf, 0, offset, Charsets.UTF_8)
    }

    private fun guessMime(name: String): String = when (name.substringAfterLast('.').lowercase()) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        else -> "image/jpeg"
    }

    private fun jsonOk(json: String): Response =
        newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", json)

    private fun withCors(res: Response): Response {
        res.addHeader("Access-Control-Allow-Origin", "*")
        res.addHeader("Access-Control-Allow-Methods", "GET, HEAD, POST, DELETE, OPTIONS")
        res.addHeader("Access-Control-Allow-Headers", "Content-Type, Range, X-Filename, X-Type, X-Duration, X-Label")
        return res
    }
}
