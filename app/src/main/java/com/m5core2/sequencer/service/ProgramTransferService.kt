package com.m5core2.sequencer.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import androidx.core.app.NotificationCompat
import com.m5core2.sequencer.MainActivity
import com.m5core2.sequencer.R
import com.m5core2.sequencer.data.AudioAssetInfo
import com.m5core2.sequencer.data.ControllerApiClient
import com.m5core2.sequencer.data.ControllerApiException
import com.m5core2.sequencer.data.ControllerDiscovery
import com.m5core2.sequencer.data.FirebaseCatalogClient
import com.m5core2.sequencer.data.FormatUtils
import com.m5core2.sequencer.data.NetworkUtils
import com.m5core2.sequencer.data.Sha256Utils
import com.m5core2.sequencer.data.UploadNeedItem
import com.m5core2.sequencer.data.UploadStartResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

class ProgramTransferService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var controllerClient: ControllerApiClient
    private lateinit var discovery: ControllerDiscovery
    private val firebaseClient = FirebaseCatalogClient()

    private var transferJob: Job? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotificationUpdateMs: Long = 0L

    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var activeTargetHost: String = ""

    @Volatile
    private var activePort: Int = 80

    @Volatile
    private var activeWifiNetwork: Network? = null

    @Volatile
    private var activeCacheDir: File? = null

    override fun onCreate() {
        super.onCreate()
        controllerClient = ControllerApiClient(applicationContext)
        discovery = ControllerDiscovery(applicationContext)
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val req = TransferStateHolder.lastRequest
                if (req == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundSafe("Подготовка установки", req.program.name, 0)
                launchTransfer(req)
            }
            ACTION_CANCEL -> {
                cancelCurrentTransfer()
            }
            ACTION_CLEAR_CACHE -> {
                serviceScope.launch {
                    val req = TransferStateHolder.lastRequest
                    if (req != null) {
                        clearProgramCache(getProgramCacheDir(req.program.fileName))
                    }
                    TransferStateHolder.resetToIdle()
                    stopSelf()
                }
            }
            else -> {
                if (transferJob?.isActive != true) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseLocks()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun cancelCurrentTransfer() {
        val jobToCancel = transferJob
        val sessionToCancel = activeSessionId
        val host = activeTargetHost
        val port = activePort
        val net = activeWifiNetwork
        val cacheDirToClean = activeCacheDir

        activeSessionId = null
        jobToCancel?.cancel(CancellationException("Отменено пользователем"))

        serviceScope.launch {
            withContext(NonCancellable) {
                if (!sessionToCancel.isNullOrBlank() && host.isNotBlank()) {
                    runCatching {
                        controllerClient.uploadCancel(host, port, sessionToCancel, net)
                    }
                }
                if (cacheDirToClean != null) {
                    clearProgramCache(cacheDirToClean)
                }
            }
            releaseLocks()
            TransferStateHolder.update(
                TransferUiState(
                    stage = TransferStage.CANCELED,
                    detailText = "Установка отменена"
                )
            )
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun launchTransfer(req: TransferRequest) {
        if (transferJob?.isActive == true) return

        activeTargetHost = req.host
        activePort = req.port
        activeSessionId = null
        val programCacheDir = getProgramCacheDir(req.program.fileName)
        activeCacheDir = programCacheDir

        transferJob = serviceScope.launch {
            acquireLocks()
            try {
                runTransferPipeline(req, programCacheDir)
            } catch (ce: CancellationException) {
                val session = activeSessionId
                activeSessionId = null
                if (!session.isNullOrBlank()) {
                    withContext(NonCancellable) {
                        runCatching { controllerClient.uploadCancel(activeTargetHost, req.port, session, activeWifiNetwork) }
                    }
                }
                clearProgramCache(programCacheDir)
                if (TransferStateHolder.state.value.stage != TransferStage.CANCELED) {
                    TransferStateHolder.update(
                        TransferUiState(stage = TransferStage.CANCELED, detailText = "Установка отменена")
                    )
                }
            } catch (ex: TransferFatalException) {
                if (!ex.keepCache) {
                    clearProgramCache(programCacheDir)
                }
                TransferStateHolder.update(
                    TransferUiState(
                        stage = TransferStage.ERROR,
                        programName = req.program.name,
                        fileName = req.program.fileName,
                        errorMessage = ex.message ?: "Ошибка установки",
                        canResume = ex.canResume
                    )
                )
            } catch (t: Throwable) {
                TransferStateHolder.update(
                    TransferUiState(
                        stage = TransferStage.ERROR,
                        programName = req.program.name,
                        fileName = req.program.fileName,
                        errorMessage = t.message ?: "Неизвестная ошибка передачи",
                        canResume = true
                    )
                )
            } finally {
                releaseLocks()
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private data class PreparedLocalFiles(
        val programFile: File,
        val imageFile: File?,
        val audioFiles: Map<String, File>,
        val verifiedAudioMeta: List<AudioAssetInfo>
    )

    private data class PrefetchedChunk(
        val offset: Long,
        val length: Int,
        val buffer: ByteArray
    )

    private suspend fun refreshResolvedTarget(rawHost: String): Pair<String, Network?> {
        val wifiNet = NetworkUtils.findWifiNetwork(applicationContext)
        activeWifiNetwork = wifiNet
        var resolved = NetworkUtils.resolveHostToIpv4(applicationContext, rawHost, wifiNet)
        if (!NetworkUtils.isIpv4Literal(resolved) && resolved.endsWith(".local", ignoreCase = true)) {
            val found = discovery.discoverFirst(timeoutMs = 3_000L)
            if (found != null && found.host.isNotBlank()) {
                resolved = found.host
            }
        }
        activeTargetHost = resolved
        return resolved to wifiNet
    }

    private suspend fun runTransferPipeline(req: TransferRequest, cacheDir: File) {
        val program = req.program
        val baseUrl = req.manifest.baseDownloadUrl

        // ================= STAGE 1: DOWNLOAD TO PHONE CACHE =================
        val prepared = downloadAllFilesToPhoneCache(req, cacheDir, baseUrl)

        // ================= STAGE 2: RESOLVE CONTROLLER IP ONCE & UPLOAD =================
        // Resolving m5sequencer.local -> numeric IPv4 once removes ~1s per-chunk mDNS lookup latency
        // and prevents spurious UnknownHostException pauses during transfer.
        refreshResolvedTarget(req.host)

        val startResp = openUploadSessionWithRetry(req, prepared)
        activeSessionId = startResp.session

        uploadAllNeededFiles(req, prepared, startResp)

        // ================= STAGE 3: FINISH & POLL /api/status =================
        finishAndWaitForController(req, prepared)

        // Cleanup phone cache on success
        clearProgramCache(cacheDir)
        activeSessionId = null

        TransferStateHolder.update(
            TransferUiState(
                stage = TransferStage.DONE,
                programName = program.name,
                fileName = program.fileName,
                progressPercent = 100,
                detailText = "Установлено на контроллер"
            )
        )
    }

    // ================= STAGE 1 IMPLEMENTATION =================

    private suspend fun downloadAllFilesToPhoneCache(
        req: TransferRequest,
        cacheDir: File,
        baseUrl: String
    ): PreparedLocalFiles {
        val program = req.program
        cacheDir.mkdirs()

        val progLocal = File(cacheDir, "program.json")
        val imageLocal = if (program.image.isNotBlank()) File(cacheDir, "image_${safeCacheFileName(program.image)}") else null
        val audioLocalMap = linkedMapOf<String, File>()
        for (af in program.audioFiles) {
            audioLocalMap[af.fileName] = File(cacheDir, "audio_${safeCacheFileName(af.fileName)}")
        }

        // Check phone free storage space BEFORE downloading
        var bytesNeededOnPhone = 0L
        if (!progLocal.exists() || !req.isResume) bytesNeededOnPhone += 64L * 1024L
        if (imageLocal != null && (!imageLocal.exists() || imageLocal.length() == 0L)) {
            bytesNeededOnPhone += 2L * 1024L * 1024L
        }
        for (af in program.audioFiles) {
            val f = audioLocalMap[af.fileName]!!
            if (!f.exists() || (af.size > 0L && f.length() != af.size)) {
                bytesNeededOnPhone += af.size.coerceAtLeast(1024L * 1024L)
            }
        }
        val safetyMargin = 16L * 1024L * 1024L
        val availableBytes = getAvailableCacheBytes()
        if (bytesNeededOnPhone + safetyMargin > availableBytes) {
            val needMb = FormatUtils.formatSizeMb(bytesNeededOnPhone + safetyMargin)
            val freeMb = FormatUtils.formatSizeMb(availableBytes)
            throw TransferFatalException(
                "Недостаточно свободной памяти на телефоне: нужно $needMb, свободно $freeMb. Включите в настройках «Контроллер качает сам».",
                canResume = false,
                keepCache = false
            )
        }

        val totalEstimatedBytes = program.totalAudioBytes + 32L * 1024L + (if (imageLocal != null) 256L * 1024L else 0L)
        var completedBytes = 0L
        val downloadStartTimeMs = System.currentTimeMillis()

        fun emitDownloadProgress(currentFile: String, currentFileBytes: Long, currentFileTotal: Long) {
            val totalDone = (completedBytes + currentFileBytes).coerceAtMost(maxOf(totalEstimatedBytes, completedBytes + currentFileBytes))
            val denom = maxOf(totalEstimatedBytes, completedBytes + currentFileTotal, 1L)
            val pct = ((totalDone * 100L) / denom).toInt().coerceIn(0, 99)
            val elapsedSec = maxOf(0.2, (System.currentTimeMillis() - downloadStartTimeMs) / 1000.0)
            val speed = totalDone / elapsedSec

            val pair = FormatUtils.formatBytesPair(totalDone, denom)
            val speedStr = FormatUtils.formatSpeed(speed)
            val detail = listOf(currentFile, pair, speedStr).filter { it.isNotBlank() }.joinToString(" · ")

            TransferStateHolder.update(
                TransferUiState(
                    stage = TransferStage.DOWNLOADING,
                    programName = program.name,
                    fileName = program.fileName,
                    currentFileLabel = currentFile,
                    progressPercent = pct,
                    doneBytes = totalDone,
                    totalBytes = denom,
                    speedBytesPerSec = speed,
                    detailText = detail
                )
            )
            updateNotificationThrottled("Скачивание на телефон ($pct%)", detail, pct)
        }

        emitDownloadProgress(program.fileName, 0L, 1L)

        // 1. Download program JSON
        if (!(req.isResume && progLocal.exists() && progLocal.length() > 0L)) {
            coroutineContext.ensureActive()
            try {
                val got = firebaseClient.downloadObjectToFile(baseUrl, "Programs/${program.fileName}", progLocal) { cur, tot ->
                    emitDownloadProgress(program.fileName, cur, tot)
                }
                completedBytes += got
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (!(progLocal.exists() && progLocal.length() > 0L)) {
                    throw TransferFatalException("Не удалось скачать ${program.fileName}: ${e.message}", canResume = true, keepCache = true)
                }
                completedBytes += progLocal.length()
            }
        } else {
            completedBytes += progLocal.length()
        }

        // 2. Download cover image if present
        if (imageLocal != null) {
            if (imageLocal.exists() && imageLocal.length() > 0L) {
                completedBytes += imageLocal.length()
            } else {
                coroutineContext.ensureActive()
                try {
                    val got = firebaseClient.downloadObjectToFile(baseUrl, "Images/${program.image}", imageLocal) { cur, tot ->
                        emitDownloadProgress(program.image, cur, tot)
                    }
                    completedBytes += got
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    throw TransferFatalException("Не удалось скачать обложку ${program.image}: ${e.message}", canResume = true, keepCache = true)
                }
            }
        }

        // 3. Download and verify each audio file with full-file SHA-256
        val verifiedMeta = mutableListOf<AudioAssetInfo>()
        for (af in program.audioFiles) {
            coroutineContext.ensureActive()
            val localAudio = audioLocalMap[af.fileName]!!

            var verifiedHash: String? = null
            if (localAudio.exists() && localAudio.length() > 0L && (af.size <= 0L || localAudio.length() == af.size)) {
                emitDownloadProgress("Проверка кеша: ${af.fileName}", 0L, localAudio.length())
                val (ok, computedSha256) = Sha256Utils.verifyFileSha256(localAudio, af.sha256)
                if (ok) {
                    verifiedHash = computedSha256
                    completedBytes += localAudio.length()
                    emitDownloadProgress(af.fileName, 0L, 0L)
                } else {
                    localAudio.delete()
                }
            }

            if (verifiedHash == null) {
                var attempts = 0
                while (attempts < 2 && verifiedHash == null) {
                    attempts++
                    coroutineContext.ensureActive()
                    try {
                        firebaseClient.downloadObjectToFile(baseUrl, "Sounds/${af.fileName}", localAudio) { cur, tot ->
                            emitDownloadProgress(af.fileName, cur, if (tot > 0L) tot else af.size)
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        throw TransferFatalException("Ошибка скачивания ${af.fileName}: ${e.message}", canResume = true, keepCache = true)
                    }

                    emitDownloadProgress("Проверка SHA-256: ${af.fileName}", localAudio.length(), localAudio.length())
                    val (ok, computedSha256) = Sha256Utils.verifyFileSha256(localAudio, af.sha256)
                    if (ok) {
                        verifiedHash = computedSha256
                    } else {
                        localAudio.delete()
                        if (attempts >= 2) {
                            throw TransferFatalException(
                                "Файл в облаке не совпадает с каталогом (${af.fileName})",
                                canResume = false,
                                keepCache = false
                            )
                        }
                    }
                }
                completedBytes += localAudio.length()
            }

            verifiedMeta.add(
                AudioAssetInfo(
                    fileName = af.fileName,
                    sha256 = verifiedHash!!,
                    size = localAudio.length()
                )
            )
        }

        return PreparedLocalFiles(
            programFile = progLocal,
            imageFile = imageLocal,
            audioFiles = audioLocalMap,
            verifiedAudioMeta = verifiedMeta
        )
    }

    // ================= STAGE 2 IMPLEMENTATION =================

    private suspend fun openUploadSessionWithRetry(
        req: TransferRequest,
        prepared: PreparedLocalFiles
    ): UploadStartResponse {
        var lowMemRetries = 0
        var netRetries = 0

        while (true) {
            coroutineContext.ensureActive()
            waitForWifiIfDisconnected(req.program.name, req.program.fileName)
            if (activeWifiNetwork == null || !NetworkUtils.isIpv4Literal(activeTargetHost)) {
                refreshResolvedTarget(req.host)
            }

            try {
                return controllerClient.uploadStart(
                    host = activeTargetHost,
                    port = req.port,
                    fileName = req.program.fileName,
                    programSize = prepared.programFile.length(),
                    audioFiles = prepared.verifiedAudioMeta,
                    image = if (prepared.imageFile != null) req.program.image else null,
                    imageSize = prepared.imageFile?.length(),
                    cachedNetwork = activeWifiNetwork
                )
            } catch (apiEx: ControllerApiException) {
                when (apiEx.httpCode) {
                    400 -> throw TransferFatalException(apiEx.userMessage, canResume = false, keepCache = true)
                    409 -> throw TransferFatalException(
                        apiEx.userMessage.ifBlank { "Контроллер занят другой операцией" },
                        canResume = true,
                        keepCache = true
                    )
                    503 -> {
                        lowMemRetries++
                        if (lowMemRetries > 3) {
                            throw TransferFatalException(apiEx.userMessage, canResume = true, keepCache = true)
                        }
                        delay(5_000L)
                    }
                    507 -> {
                        throw TransferFatalException(formatNoSpaceError(apiEx), canResume = false, keepCache = true)
                    }
                    else -> throw TransferFatalException(apiEx.userMessage, canResume = true, keepCache = true)
                }
            } catch (io: IOException) {
                netRetries++
                if (netRetries > 3) {
                    throw TransferFatalException(
                        "Нет связи с контроллером (${req.host}:${req.port}): ${io.message}",
                        canResume = true,
                        keepCache = true
                    )
                }
                refreshResolvedTarget(req.host)
                delay(1_500L)
            }
        }
    }

    /**
     * Pipelined double-buffered upload loop:
     * - Keeps one RandomAccessFile open per file and prefetches the next chunk into a second buffer
     *   concurrently while the current chunk is transmitted over Wi-Fi.
     * - Sends the next chunk immediately upon receiving HTTP 200 OK (using resp.received).
     * - Calls GET /api/upload/status ONLY on real I/O errors after bytes may have reached the controller.
     */
    private suspend fun uploadAllNeededFiles(
        req: TransferRequest,
        prepared: PreparedLocalFiles,
        initialStart: UploadStartResponse
    ) = coroutineScope {
        var session = initialStart.session
        var chunkMax = initialStart.chunkMax.coerceIn(4096, 2 * 1024 * 1024)
        var needList = initialStart.need

        val totalBytesToSend = needList.sumOf { it.size }.coerceAtLeast(1L)
        val receivedByKey = linkedMapOf<String, Long>()
        for (n in needList) {
            receivedByKey[fileKey(n.kind, n.fileName)] = n.offset.coerceIn(0L, n.size)
        }

        val initialOffsetSum = receivedByKey.values.sum()
        val uploadStartWallMs = System.currentTimeMillis()

        fun emitUploadProgress(currentFile: String, customDetail: String? = null) {
            val totalDone = receivedByKey.values.sum().coerceAtMost(totalBytesToSend)
            val pct = ((totalDone * 100L) / totalBytesToSend).toInt().coerceIn(0, 100)
            val elapsedSec = maxOf(0.2, (System.currentTimeMillis() - uploadStartWallMs) / 1000.0)
            val speed = maxOf(0L, totalDone - initialOffsetSum) / elapsedSec
            val pair = FormatUtils.formatBytesPair(totalDone, totalBytesToSend)
            val speedStr = FormatUtils.formatSpeed(speed)
            val detail = customDetail ?: listOf(currentFile, pair, speedStr).filter { it.isNotBlank() }.joinToString(" · ")

            TransferStateHolder.update(
                TransferUiState(
                    stage = TransferStage.UPLOADING,
                    programName = req.program.name,
                    fileName = req.program.fileName,
                    currentFileLabel = currentFile,
                    progressPercent = pct,
                    doneBytes = totalDone,
                    totalBytes = totalBytesToSend,
                    speedBytesPerSec = speed,
                    detailText = detail
                )
            )
            updateNotificationThrottled("Передача на контроллер ($pct%)", detail, pct)
        }

        var fileIdx = 0
        val shaRetryUsed = mutableSetOf<String>()

        while (fileIdx < needList.size) {
            coroutineContext.ensureActive()
            val item = needList[fileIdx]
            val localFile = resolveLocalFile(item, prepared)
                ?: throw TransferFatalException("Локальный файл не найден в кеше: ${item.fileName}", canResume = true, keepCache = true)

            val fileSize = localFile.length()
            val key = fileKey(item.kind, item.fileName)
            var offset = (receivedByKey[key] ?: item.offset).coerceIn(0L, fileSize)
            var consecutiveNoProgress = 0
            var lowMemRetries = 0
            var restartOuterLoop = false

            // Two buffers for zero-stall double-buffered disk prefetching
            var activeBuf = ByteArray(chunkMax)
            var spareBuf = ByteArray(chunkMax)

            emitUploadProgress(item.fileName)

            RandomAccessFile(localFile, "r").use { raf ->
                var readyOffset = -1L
                var readyLen = 0
                var prefetchJob: Deferred<PrefetchedChunk?>? = null

                fun readSyncIntoActive(targetOffset: Long): Int {
                    val len = minOf(chunkMax.toLong(), fileSize - targetOffset).toInt()
                    raf.seek(targetOffset)
                    raf.readFully(activeBuf, 0, len)
                    readyOffset = targetOffset
                    readyLen = len
                    return len
                }

                suspend fun drainPrefetch(): PrefetchedChunk? {
                    val job = prefetchJob
                    prefetchJob = null
                    return if (job != null) {
                        runCatching { job.await() }.getOrNull()
                    } else null
                }

                while (offset < fileSize) {
                    coroutineContext.ensureActive()

                    // Ensure activeBuf holds the exact bytes at [offset]
                    val toRead = if (readyOffset == offset && readyLen > 0) {
                        readyLen
                    } else {
                        drainPrefetch()
                        readSyncIntoActive(offset)
                    }

                    // Overlap disk read of the NEXT chunk with the network PUT of the CURRENT chunk
                    val expectedNextOffset = offset + toRead
                    if (expectedNextOffset < fileSize) {
                        val nextLen = minOf(chunkMax.toLong(), fileSize - expectedNextOffset).toInt()
                        val targetBuf = spareBuf
                        prefetchJob = async(Dispatchers.IO) {
                            raf.seek(expectedNextOffset)
                            raf.readFully(targetBuf, 0, nextLen)
                            PrefetchedChunk(expectedNextOffset, nextLen, targetBuf)
                        }
                    } else {
                        prefetchJob = null
                    }

                    try {
                        val resp = controllerClient.uploadChunk(
                            host = activeTargetHost,
                            port = req.port,
                            session = session,
                            kind = item.kind,
                            name = item.fileName,
                            offset = offset,
                            chunkBytes = activeBuf,
                            chunkLength = toRead,
                            cachedNetwork = activeWifiNetwork
                        )

                        val prevOffset = offset
                        offset = resp.received.coerceIn(0L, fileSize)
                        receivedByKey[key] = offset
                        if (offset > prevOffset) {
                            consecutiveNoProgress = 0
                            lowMemRetries = 0
                        }

                        // Collect prefetched next buffer immediately; if offset matches, swap buffers in O(1)!
                        val prefetched = drainPrefetch()
                        if (prefetched != null && prefetched.offset == offset) {
                            val oldActive = activeBuf
                            activeBuf = prefetched.buffer
                            spareBuf = oldActive
                            readyOffset = prefetched.offset
                            readyLen = prefetched.length
                        } else {
                            readyOffset = -1L
                            readyLen = 0
                        }

                        emitUploadProgress(item.fileName)
                    } catch (apiEx: ControllerApiException) {
                        drainPrefetch()
                        readyOffset = -1L
                        readyLen = 0

                        when (apiEx.httpCode) {
                            400 -> {
                                throw TransferFatalException(apiEx.userMessage, canResume = false, keepCache = true)
                            }
                            404 -> {
                                emitUploadProgress(item.fileName, "Сессия истекла — переоткрытие...")
                                val restarted = openUploadSessionWithRetry(req, prepared)
                                session = restarted.session
                                activeSessionId = session
                                chunkMax = restarted.chunkMax.coerceIn(4096, 2 * 1024 * 1024)
                                needList = restarted.need
                                receivedByKey.clear()
                                for (n in needList) {
                                    receivedByKey[fileKey(n.kind, n.fileName)] = n.offset.coerceIn(0L, n.size)
                                }
                                restartOuterLoop = true
                                break
                            }
                            409 -> {
                                if (apiEx.errorCode.equals("Offset mismatch", ignoreCase = true) && apiEx.expectedOffset != null) {
                                    val exp = apiEx.expectedOffset.coerceIn(0L, fileSize)
                                    offset = exp
                                    receivedByKey[key] = exp
                                    consecutiveNoProgress++
                                    if (consecutiveNoProgress > 5) {
                                        throw TransferFatalException(
                                            "Постоянное расхождение смещения при передаче ${item.fileName}",
                                            canResume = true,
                                            keepCache = true
                                        )
                                    }
                                } else {
                                    throw TransferFatalException(
                                        apiEx.userMessage.ifBlank { "Контроллер занят" },
                                        canResume = true,
                                        keepCache = true
                                    )
                                }
                            }
                            422 -> {
                                // SHA256 mismatch on controller -> reset local offset to 0; retry once, then error
                                offset = 0L
                                receivedByKey[key] = 0L
                                if (shaRetryUsed.contains(key)) {
                                    emitUploadProgress(item.fileName, "Ошибка SHA-256: ${item.fileName}")
                                    throw TransferFatalException(
                                        apiEx.userMessage.ifBlank { "Ошибка контрольной суммы SHA-256 при передаче ${item.fileName}" },
                                        canResume = true,
                                        keepCache = true
                                    )
                                }
                                shaRetryUsed.add(key)
                                emitUploadProgress(item.fileName, "Ошибка SHA-256 — повтор передачи ${item.fileName} с байта 0...")
                            }
                            503 -> {
                                lowMemRetries++
                                if (lowMemRetries > 3) {
                                    throw TransferFatalException(
                                        apiEx.userMessage.ifBlank { "Не хватает памяти на контроллере" },
                                        canResume = true,
                                        keepCache = true
                                    )
                                }
                                emitUploadProgress(item.fileName, "Контроллер освобождает память (повтор через 5 с)...")
                                delay(5_000L)
                            }
                            507 -> {
                                throw TransferFatalException(formatNoSpaceError(apiEx), canResume = false, keepCache = true)
                            }
                            else -> {
                                throw TransferFatalException(apiEx.userMessage, canResume = true, keepCache = true)
                            }
                        }
                    } catch (io: IOException) {
                        drainPrefetch()

                        // If Wi-Fi dropped, wait for reconnection and re-bind Network + IPv4
                        if (!NetworkUtils.isWifiConnected(applicationContext)) {
                            emitUploadProgress(item.fileName, "Wi-Fi отключён — ожидание переподключения...")
                            val reconnected = waitForWifiIfDisconnected(req.program.name, req.program.fileName)
                            if (!reconnected) {
                                throw TransferFatalException(
                                    "Wi-Fi не восстановился. Подключитесь к Wi-Fi и нажмите «Продолжить».",
                                    canResume = true,
                                    keepCache = true
                                )
                            }
                            refreshResolvedTarget(req.host)
                        } else if (io is UnknownHostException || io is ConnectException || io is NoRouteToHostException) {
                            // Failed BEFORE any bytes reached the controller: refresh IP/network and retry chunk directly
                            // (no need to stall 2s + call /api/upload/status on a pre-connect refusal)
                            consecutiveNoProgress++
                            if (consecutiveNoProgress >= 5) {
                                throw TransferFatalException(
                                    "Потеряна связь с контроллером при передаче ${item.fileName}. Нажмите «Продолжить».",
                                    canResume = true,
                                    keepCache = true
                                )
                            }
                            refreshResolvedTarget(req.host)
                            delay(400L)
                            emitUploadProgress(item.fileName, "Повтор подключения к контроллеру ($consecutiveNoProgress/5)...")
                            continue
                        } else {
                            // Real in-flight I/O error or timeout: pause 2s and sync exact received offset via /api/upload/status
                            delay(2_000L)
                        }

                        // Query GET /api/upload/status ONLY after an actual I/O failure or Wi-Fi drop
                        val beforeRecoveryOffset = offset
                        val statusResult = runCatching {
                            controllerClient.uploadStatus(activeTargetHost, req.port, session, activeWifiNetwork)
                        }
                        val statusErr = statusResult.exceptionOrNull()

                        if (statusErr is ControllerApiException && statusErr.httpCode == 404) {
                            emitUploadProgress(item.fileName, "Восстановление сессии после обрыва...")
                            val restarted = openUploadSessionWithRetry(req, prepared)
                            session = restarted.session
                            activeSessionId = session
                            chunkMax = restarted.chunkMax.coerceIn(4096, 2 * 1024 * 1024)
                            needList = restarted.need
                            receivedByKey.clear()
                            for (n in needList) {
                                receivedByKey[fileKey(n.kind, n.fileName)] = n.offset.coerceIn(0L, n.size)
                            }
                            restartOuterLoop = true
                            break
                        } else if (statusResult.isSuccess) {
                            val st = statusResult.getOrThrow()
                            val matched = st.files.firstOrNull {
                                it.kind.equals(item.kind, ignoreCase = true) && it.fileName == item.fileName
                            }
                            if (matched != null) {
                                offset = matched.received.coerceIn(0L, fileSize)
                                receivedByKey[key] = offset
                                if (offset != readyOffset) {
                                    readyOffset = -1L
                                    readyLen = 0
                                }
                            }
                            if (offset > beforeRecoveryOffset) {
                                consecutiveNoProgress = 0
                            } else {
                                consecutiveNoProgress++
                            }
                        } else {
                            consecutiveNoProgress++
                        }

                        if (consecutiveNoProgress >= 5) {
                            throw TransferFatalException(
                                "Потеряна связь с контроллером при передаче ${item.fileName}. Нажмите «Продолжить».",
                                canResume = true,
                                keepCache = true
                            )
                        }
                        emitUploadProgress(item.fileName, "Повтор передачи ${item.fileName} (попытка $consecutiveNoProgress/5)...")
                    }
                }
            }

            fileIdx = if (restartOuterLoop) 0 else fileIdx + 1
        }
    }

    // ================= STAGE 3 IMPLEMENTATION =================

    private suspend fun finishAndWaitForController(
        req: TransferRequest,
        prepared: PreparedLocalFiles
    ) {
        var finishAttempts = 0
        while (true) {
            coroutineContext.ensureActive()
            val session = activeSessionId
                ?: throw TransferFatalException("Сессия передачи закрыта", canResume = true, keepCache = true)

            TransferStateHolder.update(
                TransferUiState(
                    stage = TransferStage.FINISHING,
                    programName = req.program.name,
                    fileName = req.program.fileName,
                    progressPercent = 100,
                    detailText = "Завершение установки на контроллере..."
                )
            )
            updateNotificationThrottled("Завершение установки", req.program.name, 100)

            try {
                controllerClient.uploadFinish(activeTargetHost, req.port, session, activeWifiNetwork)
                break
            } catch (apiEx: ControllerApiException) {
                finishAttempts++
                if (finishAttempts > 3) {
                    throw TransferFatalException(apiEx.userMessage, canResume = true, keepCache = true)
                }
                when {
                    apiEx.httpCode == 404 || (apiEx.httpCode == 409 && apiEx.errorCode.equals("Incomplete", ignoreCase = true)) -> {
                        val restarted = openUploadSessionWithRetry(req, prepared)
                        activeSessionId = restarted.session
                        if (restarted.need.isNotEmpty()) {
                            uploadAllNeededFiles(req, prepared, restarted)
                        }
                    }
                    apiEx.httpCode == 503 -> delay(5_000L)
                    apiEx.httpCode == 507 -> throw TransferFatalException(formatNoSpaceError(apiEx), canResume = false, keepCache = true)
                    else -> throw TransferFatalException(apiEx.userMessage, canResume = true, keepCache = true)
                }
            } catch (io: IOException) {
                finishAttempts++
                if (finishAttempts > 3) {
                    throw TransferFatalException("Ошибка завершения установки: ${io.message}", canResume = true, keepCache = true)
                }
                refreshResolvedTarget(req.host)
                delay(1_500L)
            }
        }

        // Poll GET /api/status every ~1.2s until done or error
        var statusMisses = 0
        while (true) {
            coroutineContext.ensureActive()
            delay(1_200L)
            val status = runCatching {
                controllerClient.getStatus(activeTargetHost, req.port, activeWifiNetwork)
            }.getOrNull()
            if (status == null) {
                statusMisses++
                if (statusMisses >= 10) {
                    throw TransferFatalException(
                        "Нет ответа от контроллера на этапе завершения. Проверьте вкладку «Установленные».",
                        canResume = true,
                        keepCache = false
                    )
                }
                continue
            }
            statusMisses = 0

            val detail = status.step.ifBlank { "Установка файлов на SD-карту..." }
            TransferStateHolder.update(
                TransferUiState(
                    stage = TransferStage.FINISHING,
                    programName = req.program.name,
                    fileName = req.program.fileName,
                    progressPercent = status.progress.coerceIn(0, 100),
                    detailText = detail
                )
            )
            updateNotificationThrottled("Завершение установки", detail, status.progress)

            when (status.state) {
                "done", "idle" -> return
                "error" -> throw TransferFatalException(
                    status.error.ifBlank { "Контроллер сообщил об ошибке при финализации установки" },
                    canResume = true,
                    keepCache = true
                )
            }
        }
    }

    // ================= HELPERS =================

    private suspend fun waitForWifiIfDisconnected(programName: String, fileName: String): Boolean {
        if (NetworkUtils.isWifiConnected(applicationContext)) return true
        val deadlineMs = System.currentTimeMillis() + 90_000L
        while (System.currentTimeMillis() < deadlineMs) {
            coroutineContext.ensureActive()
            if (NetworkUtils.isWifiConnected(applicationContext)) {
                delay(1_500L)
                return true
            }
            TransferStateHolder.update(
                TransferStateHolder.state.value.copy(
                    programName = programName,
                    fileName = fileName,
                    detailText = "Ожидание подключения к Wi-Fi..."
                )
            )
            updateNotificationThrottled("Ожидание Wi-Fi...", programName, TransferStateHolder.state.value.progressPercent)
            delay(2_000L)
        }
        return NetworkUtils.isWifiConnected(applicationContext)
    }

    private fun resolveLocalFile(item: UploadNeedItem, prepared: PreparedLocalFiles): File? {
        return when (item.kind.lowercase()) {
            "program" -> prepared.programFile
            "image" -> prepared.imageFile
            "audio" -> prepared.audioFiles[item.fileName]
                ?: prepared.audioFiles.entries.firstOrNull { it.key.equals(item.fileName, ignoreCase = true) }?.value
            else -> null
        }
    }

    private fun formatNoSpaceError(ex: ControllerApiException): String {
        val need = ex.needBytes
        val free = ex.freeBytes
        if (need != null && free != null && need > free) {
            val missing = FormatUtils.formatSizeMb(need - free)
            val freeStr = FormatUtils.formatSizeMb(free)
            return "Недостаточно места на SD-карте контроллера: нужно освободить ещё $missing (свободно $freeStr)."
        }
        return ex.userMessage.ifBlank { "Недостаточно места на SD-карте контроллера" }
    }

    private fun fileKey(kind: String, fileName: String): String = "${kind.lowercase()}:$fileName"

    private fun getAvailableCacheBytes(): Long {
        val stat = StatFs(cacheDir.absolutePath)
        return stat.availableBytes
    }

    private fun getProgramCacheDir(programFileName: String): File {
        val root = File(cacheDir, "m5_upload_cache")
        return File(root, safeCacheFileName(programFileName))
    }

    private fun clearProgramCache(dir: File) {
        runCatching {
            if (dir.exists()) dir.deleteRecursively()
        }
    }

    private fun safeCacheFileName(raw: String): String {
        val md = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val hash8 = md.take(4).joinToString("") { "%02x".format(it) }
        val ext = raw.substringAfterLast('.', "").take(8).filter { it.isLetterOrDigit() }
        val ascii = raw.substringBeforeLast('.')
            .replace(Regex("[^A-Za-z0-9_-]"), "_")
            .take(24)
            .ifBlank { "file" }
        return if (ext.isNotEmpty()) "${ascii}_$hash8.$ext" else "${ascii}_$hash8"
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "m5seq:upload_wifi_lock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        runCatching {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "m5seq:upload_wake_lock")?.apply {
                setReferenceCounted(false)
                acquire(30 * 60 * 1000L)
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wifiLock = null
        wakeLock = null
    }

    // ================= FOREGROUND NOTIFICATION =================

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Установка программ M5Core2",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Прогресс скачивания и передачи программ на контроллер M5Core2"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, detail: String, progress: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, ProgramTransferService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPi = PendingIntent.getService(
            this, 1, cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_installed)
            .setContentTitle(title)
            .setContentText(detail)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progress.coerceIn(0, 100), progress <= 0)
            .setContentIntent(openPi)
            .addAction(0, "Отмена", cancelPi)
            .build()
    }

    private fun startForegroundSafe(title: String, detail: String, progress: Int) {
        val notification = buildNotification(title, detail, progress)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        lastNotificationUpdateMs = System.currentTimeMillis()
    }

    private fun updateNotificationThrottled(title: String, detail: String, progress: Int) {
        val now = System.currentTimeMillis()
        if (now - lastNotificationUpdateMs < 450L && progress < 100) return
        lastNotificationUpdateMs = now
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification(title, detail, progress))
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                stopForeground(true)
            }
        }
    }

    private class TransferFatalException(
        message: String,
        val canResume: Boolean,
        val keepCache: Boolean
    ) : Exception(message)

    companion object {
        private const val CHANNEL_ID = "m5_transfer_channel"
        private const val NOTIFICATION_ID = 4321

        const val ACTION_START = "com.m5core2.sequencer.action.START_TRANSFER"
        const val ACTION_CANCEL = "com.m5core2.sequencer.action.CANCEL_TRANSFER"
        const val ACTION_CLEAR_CACHE = "com.m5core2.sequencer.action.CLEAR_CACHE"

        fun startTransfer(context: Context, request: TransferRequest) {
            TransferStateHolder.lastRequest = request
            val intent = Intent(context, ProgramTransferService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun cancelTransfer(context: Context) {
            val intent = Intent(context, ProgramTransferService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }

        fun clearCacheAndReset(context: Context) {
            val intent = Intent(context, ProgramTransferService::class.java).apply {
                action = ACTION_CLEAR_CACHE
            }
            context.startService(intent)
        }
    }
}
