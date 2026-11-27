package com.m5core2.sequencer.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

class FirebaseCatalogClient {

    fun buildBaseDownloadUrl(bucket: String): String {
        val clean = bucket.trim().removePrefix("gs://").trimEnd('/')
        return "https://firebasestorage.googleapis.com/v0/b/${encodeSegment(clean)}/o/"
    }

    fun buildObjectUrl(baseDownloadUrl: String, objectPath: String, noCache: Boolean = false): String {
        val normalizedBase = if (baseDownloadUrl.endsWith("/")) baseDownloadUrl else "$baseDownloadUrl/"
        val encodedPath = encodeObjectPath(objectPath)
        val suffix = if (noCache) "&_t=${System.currentTimeMillis()}" else ""
        return "${normalizedBase}${encodedPath}?alt=media$suffix"
    }

    suspend fun fetchCatalog(bucket: String): CatalogManifest = withContext(Dispatchers.IO) {
        val baseUrl = buildBaseDownloadUrl(bucket)
        val manifestUrl = buildObjectUrl(baseUrl, "manifest.json", noCache = true)

        val conn = (URL(manifestUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/json")
        }

        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } }
                .orEmpty()

            if (code !in 200..299) {
                throw IllegalStateException("Firebase ($code): ${body.ifBlank { conn.responseMessage }}")
            }

            val root = JSONObject(body)
            val resolvedBase = root.optString("baseDownloadUrl", "").ifBlank { baseUrl }
            val resolvedBucket = root.optString("bucket", "").ifBlank { bucket }
            val updatedAt = root.optString("updatedAt", "")
            val progArr = root.optJSONArray("programs") ?: JSONArray()

            val programs = mutableListOf<CatalogProgram>()
            for (i in 0 until progArr.length()) {
                val obj = progArr.optJSONObject(i) ?: continue
                val fileName = obj.optString("fileName", "").trim()
                if (fileName.isEmpty()) continue

                val image = obj.optString("image", "").trim()
                val coverUrl = if (image.isNotEmpty()) {
                    buildObjectUrl(resolvedBase, "Images/$image", noCache = false)
                } else {
                    ""
                }

                val audioArr = obj.optJSONArray("audioFiles") ?: JSONArray()
                val audioList = mutableListOf<AudioAssetInfo>()
                for (j in 0 until audioArr.length()) {
                    val aObj = audioArr.optJSONObject(j) ?: continue
                    val afName = aObj.optString("fileName", "").trim()
                    if (afName.isNotEmpty()) {
                        audioList.add(
                            AudioAssetInfo(
                                fileName = afName,
                                sha256 = aObj.optString("sha256", "").trim().lowercase(Locale.ROOT),
                                size = aObj.optLong("size", 0L)
                            )
                        )
                    }
                }

                programs.add(
                    CatalogProgram(
                        fileName = fileName,
                        name = obj.optString("name", "").ifBlank { fileName.removeSuffix(".json") },
                        category = obj.optString("category", "").trim(),
                        description = obj.optString("description", "").trim(),
                        totalDurationSec = obj.optInt("totalDurationSec", 0),
                        stripLibraryVersion = obj.optString("stripLibraryVersion", "").trim(),
                        image = image,
                        audioFiles = audioList,
                        publishedAt = obj.optString("publishedAt", ""),
                        coverUrl = coverUrl
                    )
                )
            }

            CatalogManifest(
                bucket = resolvedBucket,
                baseDownloadUrl = resolvedBase,
                updatedAt = updatedAt,
                programs = programs.sortedBy { it.name.lowercase() }
            )
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Streams a file from Firebase Cloud Storage directly into [destFile] via a temporary .part file.
     * Supports cooperative coroutine cancellation and periodic byte progress callbacks.
     */
    suspend fun downloadObjectToFile(
        baseDownloadUrl: String,
        objectPath: String,
        destFile: File,
        onBytesProgress: (bytesReadSoFar: Long, contentLength: Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        val urlStr = buildObjectUrl(baseDownloadUrl, objectPath, noCache = false)
        destFile.parentFile?.mkdirs()
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        if (partFile.exists()) partFile.delete()

        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }

        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = conn.errorStream?.let {
                    BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
                }.orEmpty()
                throw IllegalStateException("Ошибка скачивания $objectPath ($code): ${errBody.ifBlank { conn.responseMessage }}")
            }

            val totalLen = conn.contentLengthLong
            var downloaded = 0L
            var lastEmitMs = 0L
            val buf = ByteArray(64 * 1024)

            conn.inputStream.use { input ->
                BufferedOutputStream(FileOutputStream(partFile), 64 * 1024).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 150L) {
                            lastEmitMs = now
                            onBytesProgress(downloaded, totalLen)
                        }
                    }
                    output.flush()
                }
            }

            if (totalLen > 0L && downloaded != totalLen) {
                partFile.delete()
                throw IllegalStateException("Скачивание прервалось: получено $downloaded из $totalLen байт ($objectPath)")
            }

            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }

            onBytesProgress(downloaded, if (totalLen > 0L) totalLen else downloaded)
            downloaded
        } catch (t: Throwable) {
            runCatching { partFile.delete() }
            throw t
        } finally {
            conn.disconnect()
        }
    }

    private fun encodeSegment(v: String): String =
        URLEncoder.encode(v, "UTF-8").replace("+", "%20")

    private fun encodeObjectPath(path: String): String =
        URLEncoder.encode(path.trimStart('/'), "UTF-8").replace("+", "%20")
}
