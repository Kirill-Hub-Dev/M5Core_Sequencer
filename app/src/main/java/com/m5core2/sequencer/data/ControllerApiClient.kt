package com.m5core2.sequencer.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

class ControllerApiClient {

    private fun buildUrl(host: String, port: Int, endpoint: String): String {
        val cleanHost = host.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .trimEnd('/')
        return "http://$cleanHost:$port$endpoint"
    }

    private fun executeRequest(
        method: String,
        urlString: String,
        jsonBody: JSONObject? = null,
        timeoutMs: Int = 5_000
    ): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
        }

        try {
            if (jsonBody != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(jsonBody.toString())
                    writer.flush()
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } }
                .orEmpty()

            if (code !in 200..299) {
                throw IllegalStateException("Контроллер ($code): ${body.ifBlank { conn.responseMessage }}")
            }
            return body
        } finally {
            conn.disconnect()
        }
    }

    suspend fun getInfo(host: String, port: Int): ControllerInfo = withContext(Dispatchers.IO) {
        val raw = executeRequest("GET", buildUrl(host, port, "/api/info"), timeoutMs = 4_000)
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
        val raw = executeRequest("GET", buildUrl(host, port, "/api/installed"), timeoutMs = 6_000)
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
        val raw = executeRequest("GET", buildUrl(host, port, "/api/status"), timeoutMs = 4_000)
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
                    put("sha256", af.sha256)
                    put("size", af.size)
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

        executeRequest("POST", buildUrl(host, port, "/api/install"), jsonBody = payload, timeoutMs = 6_000)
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
        executeRequest("POST", buildUrl(host, port, "/api/uninstall"), jsonBody = payload, timeoutMs = 8_000)
    }
}
