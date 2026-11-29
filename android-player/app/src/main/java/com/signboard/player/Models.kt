package com.signboard.player

import android.content.Context
import com.google.gson.Gson
import java.io.File

data class SlideItem(
    val id: String,
    val filename: String,
    val type: String,
    val durationSec: Int = 8,
    val label: String = ""
)

data class TickerConfig(
    val enabled: Boolean = false,
    val text: String = "WELCOME! TODAY'S SPECIAL OFFERS AVAILABLE NOW",
    val bgColor: String = "#B91C1C",
    val textColor: String = "#FFFFFF"
)

data class SignageState(
    val slides: List<SlideItem> = emptyList(),
    val ticker: TickerConfig = TickerConfig(),
    val rotation: Int = 0,
    val cloudUrl: String = ""
)

class PlaylistStore(context: Context) {
    private val gson = Gson()
    private val stateFile = File(context.filesDir, "signage_state.json")
    val mediaDir: File = File(context.filesDir, "signage_media").apply {
        if (!exists()) mkdirs()
    }

    @Synchronized
    fun load(): SignageState {
        return try {
            if (!stateFile.exists()) SignageState()
            else gson.fromJson(stateFile.readText(), SignageState::class.java) ?: SignageState()
        } catch (_: Exception) {
            SignageState()
        }
    }

    @Synchronized
    fun save(state: SignageState) {
        val tmpFile = File(stateFile.parentFile, "signage_state.json.tmp")
        tmpFile.writeText(gson.toJson(state))
        if (!tmpFile.renameTo(stateFile)) {
            stateFile.writeText(gson.toJson(state))
            tmpFile.delete()
        }
    }

    fun getMediaFile(filename: String): File {
        val safeName = filename.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(mediaDir, safeName)
    }

    fun deleteMediaFile(filename: String) {
        val file = getMediaFile(filename)
        if (file.exists()) file.delete()
    }
}
