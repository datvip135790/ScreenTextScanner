package com.screentext.scanner

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.screentext.scanner.data.ExportResult
import com.screentext.scanner.data.OcrLanguage
import com.screentext.scanner.data.ScanMode
import com.screentext.scanner.data.ScannerPrefs
import com.screentext.scanner.data.SwipeDirection
import com.screentext.scanner.data.TextExporter
import com.screentext.scanner.databinding.ActivityMainBinding
import com.screentext.scanner.service.FloatingOverlayService
import com.screentext.scanner.service.ScannerAccessibilityService
import com.screentext.scanner.ui.ScanFileAdapter
import java.io.File

class MainActivity : AppCompatActivity(), ScannerAccessibilityService.ScanListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: ScannerPrefs
    private lateinit var fileAdapter: ScanFileAdapter

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Optional notification permission */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = ScannerPrefs(this)

        requestNotificationPermissionIfNeeded()
        setupPermissionButtons()
        setupFloatingControls()
        setupSettingsControls()
        setupFileHistory()
    }

    override fun onResume() {
        super.onResume()
        ScannerAccessibilityService.addListener(this)
        refreshUiState()
    }

    override fun onPause() {
        ScannerAccessibilityService.removeListener(this)
        super.onPause()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun setupPermissionButtons() {
        binding.btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        binding.btnGrantAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    private fun setupFloatingControls() {
        binding.btnToggleFloating.setOnClickListener {
            if (FloatingOverlayService.isRunning) {
                FloatingOverlayService.stop(this)
                binding.btnToggleFloating.postDelayed({ refreshUiState() }, 200L)
            } else {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(
                        this,
                        "Hãy cấp quyền Hiển thị trên ứng dụng khác trước!",
                        Toast.LENGTH_SHORT
                    ).show()
                    binding.btnGrantOverlay.performClick()
                    return@setOnClickListener
                }
                FloatingOverlayService.start(this)
                binding.btnToggleFloating.postDelayed({ refreshUiState() }, 250L)
            }
        }

        binding.btnAdjustRegion.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(
                    this,
                    "Cần quyền Hiển thị trên ứng dụng khác để căn chỉnh vùng quét",
                    Toast.LENGTH_SHORT
                ).show()
                binding.btnGrantOverlay.performClick()
                return@setOnClickListener
            }
            FloatingOverlayService.openRegionSelector(this)
        }

        binding.btnStartManualCapture.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(
                    this,
                    "Hãy cấp quyền Hiển thị trên ứng dụng khác trước!",
                    Toast.LENGTH_SHORT
                ).show()
                binding.btnGrantOverlay.performClick()
                return@setOnClickListener
            }
            FloatingOverlayService.startManualCapture(this)
        }
    }

    private fun setupSettingsControls() {
        // Fixed Region switch
        binding.switchFixedRegion.isChecked = prefs.useFixedRegion
        binding.switchFixedRegion.setOnCheckedChangeListener { _, isChecked ->
            prefs.useFixedRegion = isChecked
            binding.tvRegionSummary.text = prefs.getRegionSummary()
        }

        // Scan Mode spinner
        val scanModes = ScanMode.entries
        binding.spinnerScanMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            scanModes.map { it.label }
        )
        binding.spinnerScanMode.setSelection(scanModes.indexOf(prefs.scanMode))
        binding.spinnerScanMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                prefs.scanMode = scanModes[pos]
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        // OCR Language spinner
        val ocrLanguages = OcrLanguage.entries
        binding.spinnerOcrLanguage.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            ocrLanguages.map { it.label }
        )
        binding.spinnerOcrLanguage.setSelection(ocrLanguages.indexOf(prefs.ocrLanguage))
        binding.spinnerOcrLanguage.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    prefs.ocrLanguage = ocrLanguages[pos]
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }

        // Swipe Direction spinner
        val directions = SwipeDirection.entries
        binding.spinnerSwipeDirection.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            directions.map { it.label }
        )
        binding.spinnerSwipeDirection.setSelection(directions.indexOf(prefs.swipeDirection))
        binding.spinnerSwipeDirection.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    prefs.swipeDirection = directions[pos]
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }

        // Smooth vertical scroll speed slider (1..10)
        binding.sliderScrollSpeed.value = prefs.scrollSpeedLevel.toFloat().coerceIn(1f, 10f)
        binding.tvScrollSpeedValue.text = formatScrollSpeedLabel(prefs.scrollSpeedLevel)
        binding.sliderScrollSpeed.addOnChangeListener { _, value, _ ->
            val level = value.toInt().coerceIn(1, 10)
            prefs.scrollSpeedLevel = level
            binding.tvScrollSpeedValue.text = formatScrollSpeedLabel(level)
        }

        // Auto-match scroll speed to OCR switch
        binding.switchAutoMatchSpeed.isChecked = prefs.autoMatchOcrSpeed
        binding.switchAutoMatchSpeed.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoMatchOcrSpeed = isChecked
        }

        // Live text highlight ("bôi đen") switch
        binding.switchLiveHighlight.isChecked = prefs.showLiveHighlight
        binding.switchLiveHighlight.setOnCheckedChangeListener { _, isChecked ->
            prefs.showLiveHighlight = isChecked
        }

        // Swipe delay slider
        val initialDelay = ((prefs.swipeDelayMs / 50L) * 50L).toFloat().coerceIn(150f, 2500f)
        binding.sliderDelay.value = initialDelay
        binding.tvDelayValue.text = "${initialDelay.toLong()} ms"
        binding.sliderDelay.addOnChangeListener { _, value, _ ->
            val ms = value.toLong()
            prefs.swipeDelayMs = ms
            binding.tvDelayValue.text = "$ms ms"
        }

        // Page headers switch
        binding.switchPageHeaders.isChecked = prefs.includePageHeaders
        binding.switchPageHeaders.setOnCheckedChangeListener { _, isChecked ->
            prefs.includePageHeaders = isChecked
        }
    }

    private fun setupFileHistory() {
        fileAdapter = ScanFileAdapter(
            onPreview = { file -> previewFile(file) },
            onCopy = { file -> copyFileContent(file) },
            onShare = { file -> shareTxtFile(file) },
            onDelete = { file -> confirmDeleteFile(file) }
        )
        binding.rvHistory.layoutManager = LinearLayoutManager(this)
        binding.rvHistory.adapter = fileAdapter
    }

    private fun refreshUiState() {
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasAccessibility = ScannerAccessibilityService.instance != null

        binding.tvOverlayStatus.text = if (hasOverlay) "Đã cấp quyền ✓" else "Chưa cấp quyền ✗"
        binding.tvOverlayStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (hasOverlay) R.color.status_ok else R.color.status_warn
            )
        )
        binding.btnGrantOverlay.visibility = if (hasOverlay) View.GONE else View.VISIBLE

        binding.tvAccessibilityStatus.text =
            if (hasAccessibility) "Đang bật ✓" else "Chưa bật ✗"
        binding.tvAccessibilityStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (hasAccessibility) R.color.status_ok else R.color.status_warn
            )
        )
        binding.btnGrantAccessibility.visibility = if (hasAccessibility) View.GONE else View.VISIBLE

        binding.btnToggleFloating.text = if (FloatingOverlayService.isRunning) {
            "Tắt Logo nổi"
        } else {
            "Bật Logo nổi"
        }

        binding.switchFixedRegion.isChecked = prefs.useFixedRegion
        binding.tvRegionSummary.text = prefs.getRegionSummary()

        refreshHistoryList()
    }

    private fun formatScrollSpeedLabel(level: Int): String {
        val desc = when {
            level <= 2 -> "Rất chậm"
            level <= 5 -> "Vừa đều"
            level <= 8 -> "Khá nhanh"
            else -> "Nhanh"
        }
        return "Mức $level ($desc)"
    }

    private fun refreshHistoryList() {
        val files = TextExporter.listSavedFiles(this)
        fileAdapter.submitList(files)
        binding.tvEmptyHistory.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun previewFile(file: File) {
        val content = try {
            file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            "Không thể đọc file: ${e.message}"
        }
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setMessage(if (content.isBlank()) "(File trống)" else content)
            .setPositiveButton("Sao chép") { _, _ -> copyFileContent(file) }
            .setNeutralButton("Chia sẻ .txt") { _, _ -> shareTxtFile(file) }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun copyFileContent(file: File) {
        val content = try {
            file.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            return
        }
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(file.name, content))
        Toast.makeText(this, "Đã sao chép toàn bộ nội dung!", Toast.LENGTH_SHORT).show()
    }

    private fun shareTxtFile(file: File) {
        val uri = FileProvider.getUriForFile(
            this,
            "$packageName.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Chia sẻ file ${file.name}"))
    }

    private fun confirmDeleteFile(file: File) {
        AlertDialog.Builder(this)
            .setTitle("Xóa file?")
            .setMessage("Bạn có chắc muốn xóa ${file.name} khỏi lịch sử ứng dụng?")
            .setPositiveButton("Xóa") { _, _ ->
                file.delete()
                refreshHistoryList()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    override fun onScanFinished(result: ExportResult?, reason: String) {
        runOnUiThread {
            refreshHistoryList()
        }
    }
}
