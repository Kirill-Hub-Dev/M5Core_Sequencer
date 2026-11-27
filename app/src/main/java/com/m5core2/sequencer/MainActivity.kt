package com.m5core2.sequencer

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.m5core2.sequencer.data.CatalogManifest
import com.m5core2.sequencer.data.CatalogProgram
import com.m5core2.sequencer.data.ControllerApiClient
import com.m5core2.sequencer.data.ControllerDiscovery
import com.m5core2.sequencer.data.ControllerInfo
import com.m5core2.sequencer.data.ControllerTaskStatus
import com.m5core2.sequencer.data.FirebaseCatalogClient
import com.m5core2.sequencer.data.FormatUtils
import com.m5core2.sequencer.data.InstalledProgram
import com.m5core2.sequencer.data.Prefs
import com.m5core2.sequencer.service.ProgramTransferService
import com.m5core2.sequencer.service.TransferRequest
import com.m5core2.sequencer.service.TransferStage
import com.m5core2.sequencer.service.TransferStateHolder
import com.m5core2.sequencer.service.TransferUiState
import com.m5core2.sequencer.ui.InstalledAdapter
import com.m5core2.sequencer.ui.ProgramAdapter
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private val firebaseClient = FirebaseCatalogClient()
    private lateinit var controllerClient: ControllerApiClient
    private lateinit var discovery: ControllerDiscovery

    // Views
    private lateinit var btnRefresh: ImageButton
    private lateinit var btnSettings: ImageButton
    private lateinit var controllerStatusBar: LinearLayout
    private lateinit var statusDot: View
    private lateinit var tvControllerStatus: TextView
    private lateinit var progressBanner: LinearLayout
    private lateinit var tvProgressTitle: TextView
    private lateinit var tvProgressPercent: TextView
    private lateinit var tvProgressDetail: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var progressActionsRow: LinearLayout
    private lateinit var btnCancelTransfer: MaterialButton
    private lateinit var btnResumeTransfer: MaterialButton
    private lateinit var btnDismissError: MaterialButton
    private lateinit var categoryScroll: View
    private lateinit var chipGroupCategories: ChipGroup
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var tvEmptyState: TextView
    private lateinit var bottomNav: BottomNavigationView

    // Adapters
    private lateinit var catalogAdapter: ProgramAdapter
    private lateinit var installedAdapter: InstalledAdapter

    // App State
    private var currentTab: Int = R.id.nav_catalog
    private var catalogManifest: CatalogManifest? = null
    private var selectedCategory: String = CATEGORY_ALL
    private var controllerOnline: Boolean = false
    private var controllerInfo: ControllerInfo? = null
    private var installedPrograms: List<InstalledProgram> = emptyList()
    private var controllerTaskStatus: ControllerTaskStatus = ControllerTaskStatus("idle", "", "", 0, "", "")
    private var phoneTransferState: TransferUiState = TransferUiState()
    private var lastHandledTransferEventId: Long = -1L
    private var pollJob: Job? = null

    private var pendingTransferAfterPerm: TransferRequest? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Proceed with foreground service transfer regardless of whether user granted or denied notification permission
        val req = pendingTransferAfterPerm
        pendingTransferAfterPerm = null
        if (req != null) {
            ProgramTransferService.startTransfer(this, req)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = Prefs(this)
        controllerClient = ControllerApiClient(applicationContext)
        discovery = ControllerDiscovery(this)

        bindViews()
        setupAdapters()
        setupListeners()
        observePhoneTransferState()

        refreshAll(tryMdnsOnFail = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        pollJob?.cancel()
    }

    private fun bindViews() {
        btnRefresh = findViewById(R.id.btnRefresh)
        btnSettings = findViewById(R.id.btnSettings)
        controllerStatusBar = findViewById(R.id.controllerStatusBar)
        statusDot = findViewById(R.id.statusDot)
        tvControllerStatus = findViewById(R.id.tvControllerStatus)
        progressBanner = findViewById(R.id.progressBanner)
        tvProgressTitle = findViewById(R.id.tvProgressTitle)
        tvProgressPercent = findViewById(R.id.tvProgressPercent)
        tvProgressDetail = findViewById(R.id.tvProgressDetail)
        progressBar = findViewById(R.id.progressBar)
        progressActionsRow = findViewById(R.id.progressActionsRow)
        btnCancelTransfer = findViewById(R.id.btnCancelTransfer)
        btnResumeTransfer = findViewById(R.id.btnResumeTransfer)
        btnDismissError = findViewById(R.id.btnDismissError)
        categoryScroll = findViewById(R.id.categoryScroll)
        chipGroupCategories = findViewById(R.id.chipGroupCategories)
        swipeRefresh = findViewById(R.id.swipeRefresh)
        recyclerView = findViewById(R.id.recyclerView)
        tvEmptyState = findViewById(R.id.tvEmptyState)
        bottomNav = findViewById(R.id.bottomNav)
    }

    private fun setupAdapters() {
        recyclerView.layoutManager = LinearLayoutManager(this)

        catalogAdapter = ProgramAdapter { program, isInstalled ->
            confirmAndInstall(program, isInstalled)
        }
        installedAdapter = InstalledAdapter { installed ->
            confirmAndUninstall(installed)
        }

        recyclerView.adapter = catalogAdapter
    }

    private fun setupListeners() {
        btnRefresh.setOnClickListener { refreshAll(tryMdnsOnFail = !controllerOnline) }
        btnSettings.setOnClickListener { showSettingsDialog() }
        controllerStatusBar.setOnClickListener { showSettingsDialog() }

        btnCancelTransfer.setOnClickListener {
            ProgramTransferService.cancelTransfer(this)
        }

        btnResumeTransfer.setOnClickListener {
            val prev = TransferStateHolder.lastRequest
            if (prev != null) {
                startPhoneTransferWithPermissionCheck(
                    prev.copy(
                        host = prefs.controllerHost,
                        port = prefs.controllerPort,
                        isResume = true
                    )
                )
            }
        }

        btnDismissError.setOnClickListener {
            ProgramTransferService.clearCacheAndReset(this)
        }

        swipeRefresh.setColorSchemeColors(ContextCompat.getColor(this, R.color.accent_emerald))
        swipeRefresh.setOnRefreshListener { refreshAll(tryMdnsOnFail = !controllerOnline) }

        bottomNav.setOnItemSelectedListener { item ->
            currentTab = item.itemId
            applyTabUI()
            true
        }
    }

    private fun observePhoneTransferState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TransferStateHolder.state.collect { st ->
                    phoneTransferState = st
                    updateProgressBanner()
                    renderCurrentList()

                    if (st.eventId != lastHandledTransferEventId) {
                        if (st.stage == TransferStage.DONE) {
                            lastHandledTransferEventId = st.eventId
                            Toast.makeText(
                                this@MainActivity,
                                "Установлено на контроллер: ${st.programName}",
                                Toast.LENGTH_SHORT
                            ).show()
                            TransferStateHolder.resetToIdle()
                            fetchControllerState()
                            renderCurrentList()
                        } else if (st.stage == TransferStage.CANCELED) {
                            lastHandledTransferEventId = st.eventId
                            Toast.makeText(this@MainActivity, "Установка отменена", Toast.LENGTH_SHORT).show()
                            TransferStateHolder.resetToIdle()
                            fetchControllerState()
                            renderCurrentList()
                        }
                    }
                }
            }
        }
    }

    private fun applyTabUI() {
        if (currentTab == R.id.nav_catalog) {
            categoryScroll.visibility = View.VISIBLE
            if (recyclerView.adapter !== catalogAdapter) {
                recyclerView.adapter = catalogAdapter
            }
        } else {
            categoryScroll.visibility = View.GONE
            if (recyclerView.adapter !== installedAdapter) {
                recyclerView.adapter = installedAdapter
            }
        }
        renderCurrentList()
    }

    private fun refreshAll(tryMdnsOnFail: Boolean = false) {
        swipeRefresh.isRefreshing = true
        lifecycleScope.launch {
            // 1. Load Firebase Catalog (lightweight manifest.json only)
            runCatching {
                firebaseClient.fetchCatalog(prefs.firebaseBucket)
            }.onSuccess { manifest ->
                catalogManifest = manifest
                rebuildCategoryChips(manifest.programs)
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "Ошибка каталога: ${err.message}", Toast.LENGTH_LONG).show()
            }

            // 2. Connect to M5Core2 Controller over Wi-Fi (avoid unnecessary /api/status polling if phone transfer is uploading chunks)
            var connected = fetchControllerState()
            if (!connected && tryMdnsOnFail && !phoneTransferState.isActive) {
                setStatusBar(R.color.accent_amber, "Поиск контроллера M5Core2 в сети Wi-Fi...")
                val found = discovery.discoverFirst(timeoutMs = 3_500L)
                if (found != null) {
                    prefs.controllerHost = found.host
                    prefs.controllerPort = found.port
                    connected = fetchControllerState()
                }
            }

            if (!connected && !phoneTransferState.isActive) {
                controllerOnline = false
                controllerInfo = null
                installedPrograms = emptyList()
                setStatusBar(
                    R.color.accent_red,
                    "Нет связи с ${prefs.controllerHost}:${prefs.controllerPort} — нажмите для настройки"
                )
            }

            swipeRefresh.isRefreshing = false
            renderCurrentList()
        }
    }

    private suspend fun fetchControllerState(): Boolean {
        val host = prefs.controllerHost
        val port = prefs.controllerPort
        if (host.isBlank()) return false

        return runCatching {
            val info = controllerClient.getInfo(host, port)
            val installed = controllerClient.getInstalled(host, port)
            // Do not poll /api/status during active chunk transfer from phone (per spec)
            val status = if (!phoneTransferState.isActive) {
                controllerClient.getStatus(host, port)
            } else {
                ControllerTaskStatus("idle", "", "", 0, "", "")
            }

            controllerOnline = true
            controllerInfo = info
            installedPrograms = installed
            controllerTaskStatus = status

            val sdPart = if (info.sdFreeMb >= 0) {
                val gb = info.sdFreeMb / 1024.0
                if (gb >= 1.0) String.format(" · SD свободно %.1f ГБ", gb) else " · SD свободно ${info.sdFreeMb} МБ"
            } else ""
            val modeTag = if (prefs.controllerDownloadsSelf) " · контроллер сам" else ""
            setStatusBar(
                R.color.accent_emerald,
                "${info.device} ($host)$sdPart · программ: ${installed.size}$modeTag"
            )
            updateProgressBanner()
            if (!phoneTransferState.isActive && status.isBusy) {
                startFallbackStatusPolling()
            }
            true
        }.getOrElse {
            false
        }
    }

    private fun setStatusBar(dotColorRes: Int, text: String) {
        val bg = statusDot.background?.mutate()
        if (bg is GradientDrawable) {
            bg.setColor(ContextCompat.getColor(this, dotColorRes))
        }
        tvControllerStatus.text = text
    }

    private fun isAnyTransferBusy(): Boolean =
        phoneTransferState.isActive || controllerTaskStatus.isBusy

    private fun activeTaskFileName(): String =
        if (phoneTransferState.isActive) phoneTransferState.fileName else controllerTaskStatus.fileName

    private fun updateProgressBanner() {
        val ph = phoneTransferState
        when (ph.stage) {
            TransferStage.DOWNLOADING -> {
                progressBanner.visibility = View.VISIBLE
                tvProgressTitle.setTextColor(ContextCompat.getColor(this, R.color.accent_sky))
                tvProgressTitle.text = "Скачивание на телефон · ${ph.programName}"
                tvProgressPercent.visibility = View.VISIBLE
                tvProgressPercent.text = "${ph.progressPercent}%"
                tvProgressDetail.text = ph.detailText
                progressBar.visibility = View.VISIBLE
                progressBar.progress = ph.progressPercent
                progressActionsRow.visibility = View.VISIBLE
                btnCancelTransfer.visibility = View.VISIBLE
                btnResumeTransfer.visibility = View.GONE
                btnDismissError.visibility = View.GONE
                return
            }
            TransferStage.UPLOADING -> {
                progressBanner.visibility = View.VISIBLE
                tvProgressTitle.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
                tvProgressTitle.text = "Передача на контроллер · ${ph.programName}"
                tvProgressPercent.visibility = View.VISIBLE
                tvProgressPercent.text = "${ph.progressPercent}%"
                tvProgressDetail.text = ph.detailText
                progressBar.visibility = View.VISIBLE
                progressBar.progress = ph.progressPercent
                progressActionsRow.visibility = View.VISIBLE
                btnCancelTransfer.visibility = View.VISIBLE
                btnResumeTransfer.visibility = View.GONE
                btnDismissError.visibility = View.GONE
                return
            }
            TransferStage.FINISHING -> {
                progressBanner.visibility = View.VISIBLE
                tvProgressTitle.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
                tvProgressTitle.text = "Завершение установки · ${ph.programName}"
                tvProgressPercent.visibility = View.VISIBLE
                tvProgressPercent.text = "${ph.progressPercent}%"
                tvProgressDetail.text = ph.detailText
                progressBar.visibility = View.VISIBLE
                progressBar.progress = ph.progressPercent
                progressActionsRow.visibility = View.GONE
                return
            }
            TransferStage.ERROR -> {
                progressBanner.visibility = View.VISIBLE
                tvProgressTitle.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
                tvProgressTitle.text = "Ошибка установки · ${ph.programName}"
                tvProgressPercent.visibility = View.GONE
                tvProgressDetail.text = ph.errorMessage
                progressBar.visibility = View.GONE
                progressActionsRow.visibility = View.VISIBLE
                btnCancelTransfer.visibility = View.GONE
                btnResumeTransfer.visibility = if (ph.canResume && TransferStateHolder.lastRequest != null) View.VISIBLE else View.GONE
                btnDismissError.visibility = View.VISIBLE
                return
            }
            else -> {}
        }

        // Fallback controller-side task status (legacy /api/install or /api/uninstall)
        val status = controllerTaskStatus
        if (status.isBusy) {
            progressBanner.visibility = View.VISIBLE
            tvProgressTitle.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
            tvProgressTitle.text = if (status.action == "uninstall") {
                "Контроллер удаляет: ${status.fileName}"
            } else {
                "Контроллер скачивает: ${status.fileName}"
            }
            tvProgressPercent.visibility = View.VISIBLE
            tvProgressPercent.text = "${status.progress}%"
            tvProgressDetail.text = status.step.ifBlank { "Выполнение операции на контроллере..." }
            progressBar.visibility = View.VISIBLE
            progressBar.progress = status.progress
            progressActionsRow.visibility = View.GONE
        } else {
            progressBanner.visibility = View.GONE
        }
    }

    private fun startFallbackStatusPolling() {
        if (pollJob?.isActive == true) return
        pollJob = lifecycleScope.launch {
            while (isActive) {
                delay(1_200L)
                if (phoneTransferState.isActive) break
                val status = runCatching {
                    controllerClient.getStatus(prefs.controllerHost, prefs.controllerPort)
                }.getOrNull() ?: break

                controllerTaskStatus = status
                updateProgressBanner()
                renderCurrentList()

                if (!status.isBusy) {
                    if (status.state == "error" && status.error.isNotBlank()) {
                        Toast.makeText(this@MainActivity, "Ошибка контроллера: ${status.error}", Toast.LENGTH_LONG).show()
                    } else if (status.state == "done") {
                        val msg = if (status.action == "uninstall") {
                            "Удалено с контроллера: ${status.fileName}"
                        } else {
                            "Установлено на контроллер: ${status.fileName}"
                        }
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                    fetchControllerState()
                    renderCurrentList()
                    break
                }
            }
        }
    }

    private fun rebuildCategoryChips(programs: List<CatalogProgram>) {
        val categories = linkedSetOf<String>()
        categories.add(CATEGORY_ALL)
        var hasUncategorized = false
        for (p in programs) {
            if (p.category.isNotBlank()) categories.add(p.category)
            else hasUncategorized = true
        }
        if (hasUncategorized) categories.add(CATEGORY_UNCATEGORIZED)

        if (!categories.contains(selectedCategory)) {
            selectedCategory = CATEGORY_ALL
        }

        chipGroupCategories.removeAllViews()
        for (cat in categories) {
            val chip = Chip(this).apply {
                text = when (cat) {
                    CATEGORY_ALL -> getString(R.string.all_categories)
                    CATEGORY_UNCATEGORIZED -> getString(R.string.uncategorized)
                    else -> cat
                }
                isCheckable = true
                isChecked = (cat == selectedCategory)
                setChipBackgroundColorResource(R.color.chip_bg_selector)
                isCheckedIconVisible = false
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                setOnClickListener {
                    selectedCategory = cat
                    renderCurrentList()
                }
            }
            chipGroupCategories.addView(chip)
        }
    }

    private fun renderCurrentList() {
        val installedSetLower = installedPrograms.map { it.fileName.lowercase() }.toSet()
        val busy = isAnyTransferBusy()

        if (currentTab == R.id.nav_catalog) {
            val allProgs = catalogManifest?.programs.orEmpty()
            val filtered = when (selectedCategory) {
                CATEGORY_ALL -> allProgs
                CATEGORY_UNCATEGORIZED -> allProgs.filter { it.category.isBlank() }
                else -> allProgs.filter { it.category.equals(selectedCategory, ignoreCase = true) }
            }
            catalogAdapter.submitData(
                newItems = filtered,
                installedSet = installedSetLower,
                isBusy = busy,
                activeFileName = activeTaskFileName()
            )
            tvEmptyState.text = getString(R.string.empty_catalog)
            tvEmptyState.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        } else {
            val catalogMap = catalogManifest?.programs
                ?.associateBy { it.fileName.lowercase() }
                .orEmpty()

            val enriched = installedPrograms.map { inst ->
                val catMatch = catalogMap[inst.fileName.lowercase()]
                inst.copy(
                    name = inst.name.ifBlank { catMatch?.name ?: inst.fileName },
                    category = inst.category.ifBlank { catMatch?.category.orEmpty() },
                    description = inst.description.ifBlank { catMatch?.description.orEmpty() },
                    totalDurationSec = if (inst.totalDurationSec > 0) inst.totalDurationSec else (catMatch?.totalDurationSec ?: 0),
                    coverUrl = catMatch?.coverUrl.orEmpty()
                )
            }
            installedAdapter.submitData(enriched, busy)
            tvEmptyState.text = if (!controllerOnline) {
                "Нет подключения к контроллеру M5Core2.\nНажмите на верхнюю строку состояния, чтобы указать IP."
            } else {
                getString(R.string.empty_installed)
            }
            tvEmptyState.visibility = if (enriched.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun confirmAndInstall(program: CatalogProgram, alreadyInstalled: Boolean) {
        if (!controllerOnline) {
            Toast.makeText(this, "Сначала подключитесь к контроллеру M5Core2", Toast.LENGTH_SHORT).show()
            showSettingsDialog()
            return
        }
        val manifest = catalogManifest ?: return
        val actionWord = if (alreadyInstalled) "Переустановить" else "Установить"
        val sizeText = if (program.totalAudioBytes > 0L) FormatUtils.formatSizeMb(program.totalAudioBytes) else ""

        val message = if (prefs.controllerDownloadsSelf) {
            val sizePart = if (sizeText.isNotEmpty()) "\nОбъём аудио: ~$sizeText (скачает сам контроллер по Wi-Fi)." else ""
            "Программа «${program.name}» будет загружена контроллером напрямую из Firebase на SD-карту.$sizePart"
        } else {
            val sizePart = if (sizeText.isNotEmpty()) "\nОбъём аудио: ~$sizeText (быстрая передача через телефон по локальной сети)." else ""
            "Телефон скачает файлы «${program.name}» во временный кеш и передаст их контроллеру по Wi-Fi.$sizePart"
        }

        AlertDialog.Builder(this)
            .setTitle("$actionWord на контроллер?")
            .setMessage(message)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(actionWord) { _, _ ->
                if (prefs.controllerDownloadsSelf) {
                    launchLegacyControllerInstall(program, manifest)
                } else {
                    val req = TransferRequest(
                        host = prefs.controllerHost,
                        port = prefs.controllerPort,
                        program = program,
                        manifest = manifest,
                        isResume = false
                    )
                    startPhoneTransferWithPermissionCheck(req)
                }
            }
            .show()
    }

    private fun startPhoneTransferWithPermissionCheck(request: TransferRequest) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingTransferAfterPerm = request
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        ProgramTransferService.startTransfer(this, request)
    }

    private fun launchLegacyControllerInstall(program: CatalogProgram, manifest: CatalogManifest) {
        lifecycleScope.launch {
            runCatching {
                controllerClient.sendInstallCommand(
                    host = prefs.controllerHost,
                    port = prefs.controllerPort,
                    program = program,
                    bucket = manifest.bucket,
                    baseDownloadUrl = manifest.baseDownloadUrl
                )
            }.onSuccess {
                controllerTaskStatus = ControllerTaskStatus(
                    state = "installing",
                    action = "install",
                    fileName = program.fileName,
                    progress = 1,
                    step = "Команда принята контроллером...",
                    error = ""
                )
                updateProgressBanner()
                renderCurrentList()
                startFallbackStatusPolling()
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "Не удалось отправить команду: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun confirmAndUninstall(program: InstalledProgram) {
        if (!controllerOnline) {
            Toast.makeText(this, "Нет связи с контроллером M5Core2", Toast.LENGTH_SHORT).show()
            return
        }

        val checkBox = CheckBox(this).apply {
            text = "Удалить неиспользуемые аудиофайлы и обложку с SD-карты"
            isChecked = true
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setPadding(48, 16, 48, 8)
        }

        AlertDialog.Builder(this)
            .setTitle("Удалить «${program.name}»?")
            .setMessage("Контроллер удалит файл ${program.fileName} со своей SD-карты. Файлы, нужные другим программам, сохранятся.")
            .setView(checkBox)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_uninstall) { _, _ ->
                val cleanup = checkBox.isChecked
                lifecycleScope.launch {
                    runCatching {
                        controllerClient.sendUninstallCommand(
                            host = prefs.controllerHost,
                            port = prefs.controllerPort,
                            fileName = program.fileName,
                            cleanupAssets = cleanup
                        )
                    }.onSuccess {
                        controllerTaskStatus = ControllerTaskStatus(
                            state = "uninstalling",
                            action = "uninstall",
                            fileName = program.fileName,
                            progress = 50,
                            step = "Удаление на контроллере...",
                            error = ""
                        )
                        updateProgressBanner()
                        renderCurrentList()
                        startFallbackStatusPolling()
                    }.onFailure { err ->
                        Toast.makeText(this@MainActivity, "Ошибка удаления: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }

    private fun showSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val etHost = view.findViewById<EditText>(R.id.etControllerHost)
        val etPort = view.findViewById<EditText>(R.id.etControllerPort)
        val etBucket = view.findViewById<EditText>(R.id.etFirebaseBucket)
        val switchSelf = view.findViewById<MaterialSwitch>(R.id.switchControllerDownloadsSelf)
        val btnDiscover = view.findViewById<MaterialButton>(R.id.btnDiscoverMdns)
        val tvDiscoverStatus = view.findViewById<TextView>(R.id.tvDiscoverStatus)

        etHost.setText(prefs.controllerHost)
        etPort.setText(prefs.controllerPort.toString())
        etBucket.setText(prefs.firebaseBucket)
        switchSelf.isChecked = prefs.controllerDownloadsSelf

        btnDiscover.setOnClickListener {
            btnDiscover.isEnabled = false
            tvDiscoverStatus.visibility = View.VISIBLE
            tvDiscoverStatus.text = "Сканирование локальной сети Wi-Fi (_m5seq._tcp)..."
            lifecycleScope.launch {
                val found = discovery.discoverFirst(timeoutMs = 5_000L)
                btnDiscover.isEnabled = true
                if (found != null) {
                    etHost.setText(found.host)
                    etPort.setText(found.port.toString())
                    tvDiscoverStatus.text = "Найден: ${found.serviceName} (${found.host}:${found.port})"
                } else {
                    tvDiscoverStatus.text = "Контроллер не ответил по mDNS. Введите IP-адрес с экрана M5Core2 вручную."
                }
            }
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setView(view)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                prefs.controllerHost = etHost.text.toString().ifBlank { Prefs.DEFAULT_HOST }
                prefs.controllerPort = etPort.text.toString().toIntOrNull() ?: Prefs.DEFAULT_PORT
                prefs.firebaseBucket = etBucket.text.toString().ifBlank { Prefs.DEFAULT_BUCKET }
                prefs.controllerDownloadsSelf = switchSelf.isChecked
                refreshAll(tryMdnsOnFail = false)
            }
            .show()
    }

    companion object {
        private const val CATEGORY_ALL = "__ALL__"
        private const val CATEGORY_UNCATEGORIZED = "__UNCATEGORIZED__"
    }
}
