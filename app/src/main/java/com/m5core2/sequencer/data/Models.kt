package com.m5core2.sequencer.data

import java.util.Locale

data class AudioAssetInfo(
    val fileName: String,
    val sha256: String,
    val size: Long
)

data class CatalogProgram(
    val fileName: String,
    val name: String,
    val category: String,
    val description: String,
    val totalDurationSec: Int,
    val stripLibraryVersion: String,
    val image: String,
    val audioFiles: List<AudioAssetInfo>,
    val publishedAt: String,
    val coverUrl: String
) {
    val totalAudioBytes: Long
        get() = audioFiles.sumOf { it.size }
}

data class CatalogManifest(
    val bucket: String,
    val baseDownloadUrl: String,
    val updatedAt: String,
    val programs: List<CatalogProgram>
)

data class InstalledProgram(
    val fileName: String,
    val name: String,
    val category: String,
    val description: String,
    val totalDurationSec: Int,
    val image: String,
    val coverUrl: String = ""
)

data class ControllerInfo(
    val device: String,
    val firmware: String,
    val stripLibraryVersion: String,
    val sdFreeMb: Long,
    val sdTotalMb: Long
)

data class ControllerTaskStatus(
    val state: String,       // idle | installing | uninstalling | done | error
    val action: String,      // install | uninstall | ""
    val fileName: String,
    val progress: Int,       // 0..100
    val step: String,
    val error: String
) {
    val isBusy: Boolean
        get() = state == "installing" || state == "uninstalling"
}

// ================= v4.32 UPLOAD SESSION MODELS =================

data class UploadNeedItem(
    val kind: String,        // audio | image | program
    val fileName: String,
    val size: Long,
    val offset: Long
)

data class UploadStartResponse(
    val session: String,
    val chunkMax: Int,
    val need: List<UploadNeedItem>
)

data class UploadChunkResponse(
    val received: Long,
    val size: Long,
    val complete: Boolean
)

data class UploadStatusFile(
    val kind: String,
    val fileName: String,
    val size: Long,
    val received: Long
)

data class UploadStatusResponse(
    val session: String,
    val files: List<UploadStatusFile>
)

class ControllerApiException(
    val httpCode: Int,
    val errorCode: String,
    val userMessage: String,
    val expectedOffset: Long? = null,
    val fileName: String? = null,
    val needBytes: Long? = null,
    val freeBytes: Long? = null
) : Exception(
    userMessage.ifBlank {
        if (errorCode.isNotBlank()) "Контроллер ($httpCode): $errorCode"
        else "Ошибка контроллера ($httpCode)"
    }
)

object FormatUtils {
    fun formatDuration(totalSec: Int): String {
        if (totalSec <= 0) return "--:--"
        val min = totalSec / 60
        val sec = totalSec % 60
        return String.format(Locale.US, "%d:%02d", min, sec)
    }

    fun formatSizeMb(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 10.0) String.format(Locale.US, "%.1f МБ", mb)
        else String.format(Locale.US, "%.2f МБ", mb)
    }

    fun formatBytesPair(doneBytes: Long, totalBytes: Long): String {
        if (totalBytes <= 0L) return ""
        val doneMb = doneBytes / (1024.0 * 1024.0)
        val totalMb = totalBytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f / %.1f МБ", doneMb, totalMb)
    }

    fun formatSpeed(bytesPerSec: Double): String {
        if (bytesPerSec <= 1.0) return ""
        val mbPerSec = bytesPerSec / (1024.0 * 1024.0)
        return if (mbPerSec >= 1.0) {
            String.format(Locale.US, "%.2f МБ/с", mbPerSec)
        } else {
            val kbPerSec = bytesPerSec / 1024.0
            String.format(Locale.US, "%.0f КБ/с", kbPerSec)
        }
    }
}
