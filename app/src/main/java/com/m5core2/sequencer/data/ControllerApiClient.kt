package com.m5core2.sequencer.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

class ControllerApiClient(private val appContext: Context) {

    private fun buildUrl(host: String, port: Int, endpoint: String): String {
        val cleanHost = host.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .trimEnd('/')
        return "http://$cleanHost:$port$endpoint"
    }

    private fun encodeQueryComponent(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun parseAndThrowApiError(httpCode: Int, rawBody: String, fallbackMessage: String?): Nothing {
        var errCode = ""
        var userMsg = ""
        var expectedOffset: Long? = null
        var fileName: String? = null
        var needBytes: Long? = null
        var freeBytes: Long? = null

        runCatching {
            if (rawBody.trim().startsWith("{")) {
                val obj = JSONObject(rawBody)
                errCode = obj.optString("error", "").trim()
                userMsg = obj.optString("message", "").trim()
                if (obj.has("expected") && !obj.isNull("expected")) {
                    expectedOffset = obj.optLong("expected")
                }
                if (obj.has("fileName") && !obj.isNull("fileName")) {
                    fileName = obj.optString("fileName", "").ifBlank { null }
                }
                if (obj.has("needBytes") && !obj.isNull("needBytes")) {
                    needBytes = obj.optLong("needBytes")
                }
                if (obj.has("freeBytes") && !obj.isNull("freeBytes")) {
                    freeBytes = obj.optLong("freeBytes")
                }
            }
        }

        if (userMsg.isBlank()) {
            userMsg = rawBody.ifBlank { fallbackMessage ?: "Ошибка HTTP $httpCode" }
        }

        throw ControllerApiException(
            httpCode = httpCode,
            errorCode = errCode,
            userMessage = userMsg,
            expectedOffset = expectedOffset,
            fileName = fileName,
            needBytes = needBytes,
            freeBytes = freeBytes
        )
    }

    private fun executeJsonRequest(
        method: String,
        urlString: String,
        jsonBody: JSONObject? = null,
        connectTimeoutMs: Int = 5_000,
        readTimeoutMs: Int = 8_000
    ): String {
        val conn = NetworkUtils.openControllerConnection(appContext, URL(urlString)).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            useCaches = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Connection", "close")
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
        }

        try {
            if (jsonBody != null) {
                val bytes = jsonBody.toString().toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { os ->
                    os.write(bytes)
                    os.flush()
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } }
                .orEmpty()

            if (code !in 200..299) {
                parseAndThrowApiError(code, body, conn.responseMessage)
            }
            return body
        } finally {
            conn.disconnect()
        }
    }

    // ================= EXISTING ENDPOINTS =================

    suspend fun getInfo(host: String, port: Int): ControllerInfo = withContext(Dispatchers.IO) {
        val raw = executeJsonRequest("GET", buildUrl(host, port, "/api/info"), connectTimeoutMs = 4_000, readTimeoutMs = 4_000)
        val json = JSONObject(raw)
        ControllerInfo(
            device = json.optString("device", "M5Core2"),
            firmware = json.optString("firmware", ""),
            stripLibraryVersion = json.optString("stripLibraryVersion", ""),
            sdFreeMb = json.optLong("sdFreeMb", -1L),
            sdTotalMb = json.optLong("sdTotalMb", -1L)
        )
    }

    suspend fun getInstalled(host: String, port: Int): List<InstalledProgram> = withContext(Dispatchers.IO) {
        val raw = executeJsonRequest("GET", buildUrl(host, port, "/api/installed"), connectTimeoutMs = 5_000, readTimeoutMs = 6_000)
        val root = JSONObject(raw)
        val arr = root.optJSONArray("programs") ?: JSONArray()
        val list = mutableListOf<InstalledProgram>()

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val fileName = obj.optString("fileName", "").trim()
            if (fileName.isEmpty()) continue
            list.add(
                InstalledProgram(
                    fileName = fileName,
                    name = obj.optString("name", "").ifBlank { fileName.removeSuffix(".json") },
                    category = obj.optString("category", "").trim(),
                    description = obj.optString("description", "").trim(),
                    totalDurationSec = obj.optInt("totalDurationSec", 0),
                    image = obj.optString("image", "").trim()
                )
            )
        }
        list.sortedBy { it.name.lowercase() }
    }

    suspend fun getStatus(host: String, port: Int): ControllerTaskStatus = withContext(Dispatchers.IO) {
        val raw = executeJsonRequest("GET", buildUrl(host, port, "/api/status"), connectTimeoutMs = 4_000, readTimeoutMs = 4_000)
        val json = JSONObject(raw)
        ControllerTaskStatus(
            state = json.optString("state", "idle"),
            action = json.optString("action", ""),
            fileName = json.optString("fileName", ""),
            progress = json.optInt("progress", 0).coerceIn(0, 100),
            step = json.optString("step", ""),
            error = json.optString("error", "")
        )
    }

    suspend fun sendInstallCommand(
        host: String,
        port: Int,
        program: CatalogProgram,
        bucket: String,
        baseDownloadUrl: String
    ) = withContext(Dispatchers.IO) {
        val audioJson = JSONArray()
        for (af in program.audioFiles) {
            audioJson.put(
                JSONObject().apply {
                    put("fileName", af.fileName)
                    put("size", af.size)
                    put("sha256", af.sha256.trim().lowercase(Locale.ROOT))
                }
            )
        }

        val payload = JSONObject().apply {
            put("fileName", program.fileName)
            put("bucket", bucket)
            put("baseDownloadUrl", baseDownloadUrl)
            put("image", program.image)
            put("stripLibraryVersion", program.stripLibraryVersion)
            put("audioFiles", audioJson)
        }

        executeJsonRequest("POST", buildUrl(host, port, "/api/install"), jsonBody = payload, connectTimeoutMs = 5_000, readTimeoutMs = 8_000)
    }

    suspend fun sendUninstallCommand(
        host: String,
        port: Int,
        fileName: String,
        cleanupAssets: Boolean
    ) = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("fileName", fileName)
            put("cleanupAssets", cleanupAssets)
        }
        executeJsonRequest("POST", buildUrl(host, port, "/api/uninstall"), jsonBody = payload, connectTimeoutMs = 5_000, readTimeoutMs = 10_000)
    }

    // ================= NEW v4.32 UPLOAD SESSION ENDPOINTS =================

    suspend fun uploadStart(
        host: String,
        port: Int,
        fileName: String,
        programSize: Long,
        audioFiles: List<AudioAssetInfo>,
        image: String?,
        imageSize: Long?
    ): UploadStartResponse = withContext(Dispatchers.IO) {
        val audioArr = JSONArray()
        for (af in audioFiles) {
            audioArr.put(
                JSONObject().apply {
                    put("fileName", af.fileName)
                    put("size", af.size)
                    put("sha256", af.sha256.trim().lowercase(Locale.ROOT))
                }
            )
        }

        val payload = JSONObject().apply {
            put("fileName", fileName)
            put("programSize", programSize)
            put("audioFiles", audioArr)
            if (!image.isNullOrBlank() && imageSize != null && imageSize > 0L) {
                put("image", image)
                put("imageSize", imageSize)
            }
        }

        val raw = executeJsonRequest(
            method = "POST",
            urlString = buildUrl(host, port, "/api/upload/start"),
            jsonBody = payload,
            connectTimeoutMs = 6_000,
            readTimeoutMs = 15_000
        )

        val root = JSONObject(raw)
        val session = root.getString("session")
        val chunkMax = root.optInt("chunkMax", 1048576).coerceAtLeast(4096)
        val needArr = root.optJSONArray("need") ?: JSONArray()
        val needList = mutableListOf<UploadNeedItem>()
        for (i in 0 until needArr.length()) {
            val obj = needArr.optJSONObject(i) ?: continue
            needList.add(
                UploadNeedItem(
                    kind = obj.optString("kind", ""),
                    fileName = obj.optString("fileName", ""),
                    size = obj.optLong("size", 0L),
                    offset = obj.optLong("offset", 0L)
                )
            )
        }
        UploadStartResponse(session = session, chunkMax = chunkMax, need = needList)
    }

    /**
     * Sends a single binary chunk via PUT /api/upload/chunk.
     * Uses fixed Content-Length (no chunked transfer-encoding, no multipart) and 30s timeout.
     */
    suspend fun uploadChunk(
        host: String,
        port: Int,
        session: String,
        kind: String,
        name: String,
        offset: Long,
        chunkBytes: ByteArray,
        chunkLength: Int
    ): UploadChunkResponse = withContext(Dispatchers.IO) {
        val query = "session=${encodeQueryComponent(session)}" +
            "&kind=${encodeQueryComponent(kind)}" +
            "&name=${encodeQueryComponent(name)}" +
            "&offset=$offset"
        val urlStr = buildUrl(host, port, "/api/upload/chunk?$query")

        val conn = NetworkUtils.openControllerConnection(appContext, URL(urlStr)).apply {
            requestMethod = "PUT"
            connectTimeout = 10_000
            readTimeout = 30_000
            doOutput = true
            useCaches = false
            setFixedLengthStreamingMode(chunkLength)
            setRequestProperty("Content-Type", "application/octet-stream")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Connection", "close")
        }

        try {
            conn.outputStream.use { os ->
                os.write(chunkBytes, 0, chunkLength)
                os.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } }
                .orEmpty()

            if (code !in 200..299) {
                parseAndThrowApiError(code, body, conn.responseMessage)
            }

            val obj = JSONObject(body)
            UploadChunkResponse(
                received = obj.optLong("received", offset + chunkLength),
                size = obj.optLong("size", 0L),
                complete = obj.optBoolean("complete", false)
            )
        } finally {
            conn.disconnect()
        }
    }

    suspend fun uploadStatus(host: String, port: Int, session: String): UploadStatusResponse = withContext(Dispatchers.IO) {
        val urlStr = buildUrl(host, port, "/api/upload/status?session=${encodeQueryComponent(session)}")
        val raw = executeJsonRequest("GET", urlStr, connectTimeoutMs = 5_000, readTimeoutMs = 10_000)
        val root = JSONObject(raw)
        val arr = root.optJSONArray("files") ?: JSONArray()
        val files = mutableListOf<UploadStatusFile>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            files.add(
                UploadStatusFile(
                    kind = obj.optString("kind", ""),
                    fileName = obj.optString("fileName", ""),
                    size = obj.optLong("size", 0L),
                    received = obj.optLong("received", 0L)
                )
            )
        }
        UploadStatusResponse(session = root.optString("session", session), files = files)
    }

    suspend fun uploadFinish(host: String, port: Int, session: String) = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply { put("session", session) }
        executeJsonRequest(
            method = "POST",
            urlString = buildUrl(host, port, "/api/upload/finish"),
            jsonBody = payload,
            connectTimeoutMs = 5_000,
            readTimeoutMs = 15_000
        )
    }

    suspend fun uploadCancel(host: String, port: Int, session: String) = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply { put("session", session) }
        executeJsonRequest(
            method = "POST",
            urlString = buildUrl(host, port, "/api/upload/cancel"),
            jsonBody = payload,
            connectTimeoutMs = 4_000,
            readTimeoutMs = 6_000
        )
    }
}
