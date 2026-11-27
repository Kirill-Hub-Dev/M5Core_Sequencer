package com.m5core2.sequencer.data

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

object FormatUtils {
    fun formatDuration(totalSec: Int): String {
        if (totalSec <= 0) return "--:--"
        val min = totalSec / 60
        val sec = totalSec % 60
        return String.format("%d:%02d", min, sec)
    }

    fun formatSizeMb(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 10.0) String.format("%.0f МБ", mb) else String.format("%.1f МБ", mb)
    }
}
