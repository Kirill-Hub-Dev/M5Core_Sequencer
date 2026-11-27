package com.m5core2.sequencer

import android.graphics.drawable.GradientDrawable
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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.m5core2.sequencer.data.CatalogManifest
import com.m5core2.sequencer.data.CatalogProgram
import com.m5core2.sequencer.data.ControllerApiClient
import com.m5core2.sequencer.data.ControllerDiscovery
import com.m5core2.sequencer.data.ControllerInfo
import com.m5core2.sequencer.data.ControllerTaskStatus
import com.m5core2.sequencer.data.FirebaseCatalogClient
import com.m5core2.sequencer.data.InstalledProgram
import com.m5core2.sequencer.data.Prefs
import com.m5core2.sequencer.ui.InstalledAdapter
import com.m5core2.sequencer.ui.ProgramAdapter
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private val firebaseClient = FirebaseCatalogClient()
    private val controllerClient = ControllerApiClient()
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
    private var taskStatus: ControllerTaskStatus = ControllerTaskStatus("idle", "", "", 0, "", "")
    private var pollJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = Prefs(this)
        discovery = ControllerDiscovery(this)

        bindViews()
        setupAdapters()
        setupListeners()

        // First boot: load catalog + try connecting (with mDNS auto-discovery fallback)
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

        swipeRefresh.setColorSchemeColors(ContextCompat.getColor(this, R.color.accent_emerald))
        swipeRefresh.setOnRefreshListener { refreshAll(tryMdnsOnFail = !controllerOnline) }

        bottomNav.setOnItemSelectedListener { item ->
            currentTab = item.itemId
            applyTabUI()
            true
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

            // 2. Connect to M5Core2 Controller over Wi-Fi
            var connected = fetchControllerState()
            if (!connected && tryMdnsOnFail) {
                setStatusBar(R.color.accent_amber, "Поиск контроллера M5Core2 в сети Wi-Fi...")
                val found = discovery.discoverFirst(timeoutMs = 3_500L)
                if (found != null) {
                    prefs.controllerHost = found.host
                    prefs.controllerPort = found.port
                    connected = fetchControllerState()
                }
            }

            if (!connected) {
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
            val status = controllerClient.getStatus(host, port)

            controllerOnline = true
            controllerInfo = info
            installedPrograms = installed
            taskStatus = status

            val sdPart = if (info.sdFreeMb >= 0) {
                val gb = info.sdFreeMb / 1024.0
                if (gb >= 1.0) String.format(" · SD свободно %.1f ГБ", gb) else " · SD свободно ${info.sdFreeMb} МБ"
            } else ""
            setStatusBar(
                R.color.accent_emerald,
                "${info.device} ($host)$sdPart · программ: ${installed.size}"
            )
            updateProgressBanner(status)
            if (status.isBusy) startStatusPolling()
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

    private fun updateProgressBanner(status: ControllerTaskStatus) {
        if (status.isBusy) {
            progressBanner.visibility = View.VISIBLE
            tvProgressTitle.text = if (status.action == "uninstall") {
                "Контроллер удаляет: ${status.fileName}"
            } else {
                "Контроллер скачивает: ${status.fileName}"
            }
            tvProgressPercent.text = "${status.progress}%"
            tvProgressDetail.text = status.step.ifBlank { "Передача данных напрямую с Firebase на SD..." }
            progressBar.progress = status.progress
        } else {
            progressBanner.visibility = View.GONE
        }
    }

    private fun startStatusPolling() {
        if (pollJob?.isActive == true) return
        pollJob = lifecycleScope.launch {
            while (isActive) {
                delay(1_200L)
                val status = runCatching {
                    controllerClient.getStatus(prefs.controllerHost, prefs.controllerPort)
                }.getOrNull() ?: break

                taskStatus = status
                updateProgressBanner(status)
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
                isBusy = taskStatus.isBusy,
                activeFileName = taskStatus.fileName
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
            installedAdapter.submitData(enriched, taskStatus.isBusy)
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
        val sizePart = if (program.totalAudioBytes > 0) {
            "\nОбъём аудио: ~${com.m5core2.sequencer.data.FormatUtils.formatSizeMb(program.totalAudioBytes)} (скачает сам контроллер по Wi-Fi)."
        } else ""

        AlertDialog.Builder(this)
            .setTitle("$actionWord на контроллер?")
            .setMessage("Программа «${program.name}» будет загружена контроллером напрямую из Firebase на SD-карту.$sizePart")
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(actionWord) { _, _ ->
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
                        taskStatus = ControllerTaskStatus(
                            state = "installing",
                            action = "install",
                            fileName = program.fileName,
                            progress = 1,
                            step = "Команда принята контроллером...",
                            error = ""
                        )
                        updateProgressBanner(taskStatus)
                        renderCurrentList()
                        startStatusPolling()
                    }.onFailure { err ->
                        Toast.makeText(this@MainActivity, "Не удалось отправить команду: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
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
                        taskStatus = ControllerTaskStatus(
                            state = "uninstalling",
                            action = "uninstall",
                            fileName = program.fileName,
                            progress = 50,
                            step = "Удаление на контроллере...",
                            error = ""
                        )
                        updateProgressBanner(taskStatus)
                        renderCurrentList()
                        startStatusPolling()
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
        val btnDiscover = view.findViewById<MaterialButton>(R.id.btnDiscoverMdns)
        val tvDiscoverStatus = view.findViewById<TextView>(R.id.tvDiscoverStatus)

        etHost.setText(prefs.controllerHost)
        etPort.setText(prefs.controllerPort.toString())
        etBucket.setText(prefs.firebaseBucket)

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
                refreshAll(tryMdnsOnFail = false)
            }
            .show()
    }

    companion object {
        private const val CATEGORY_ALL = "__ALL__"
        private const val CATEGORY_UNCATEGORIZED = "__UNCATEGORIZED__"
    }
}
