package com.example.deviceideditor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var manager: DeviceIdManager
    private lateinit var spinnerTarget: Spinner
    private lateinit var tvCurrentId: TextView
    private lateinit var btnToggleVisibility: ImageButton
    private lateinit var btnCopyId: ImageButton
    private lateinit var etCustomId: EditText

    private var selectedTarget: AppTarget = DeviceIdManager.SUPPORTED_TARGETS.first()
    private var currentIdInfo: CurrentIdInfo? = null
    private var isIdVisible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        manager = DeviceIdManager(this)
        ensureStoragePermission()

        spinnerTarget = findViewById(R.id.spinnerTarget)
        tvCurrentId = findViewById(R.id.tvCurrentId)
        btnToggleVisibility = findViewById(R.id.btnToggleVisibility)
        btnCopyId = findViewById(R.id.btnCopyId)
        etCustomId = findViewById(R.id.etCustomId)

        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            DeviceIdManager.SUPPORTED_TARGETS
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerTarget.adapter = adapter

        spinnerTarget.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedTarget = DeviceIdManager.SUPPORTED_TARGETS[position]
                refreshCurrentId()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        tvCurrentId.setOnClickListener {
            showCurrentDetailsDialog()
        }

        btnToggleVisibility.setOnClickListener {
            isIdVisible = !isIdVisible
            btnToggleVisibility.alpha = if (isIdVisible) 1.0f else 0.65f
            renderCurrentIdText()
        }

        btnCopyId.setOnClickListener {
            val id = currentIdInfo?.primaryId
            if (id.isNullOrBlank()) {
                Toast.makeText(this, "Belum ada ID yang terbaca.", Toast.LENGTH_SHORT).show()
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("DeviceID", id))
                Toast.makeText(this, "ID disalin ke clipboard.", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnChangeId).setOnClickListener {
            runDeviceIdSpoof()
        }

        findViewById<Button>(R.id.btnRestoreBackup).setOnClickListener {
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    manager.restoreLatestBackup(selectedTarget.packageName)
                }
                val msg = if (ok) "Backup terbaru berhasil dipulihkan." else "Gagal memulihkan backup."
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                if (ok) refreshCurrentId()
            }
        }
    }

    private fun refreshCurrentId() {
        lifecycleScope.launch {
            currentIdInfo = withContext(Dispatchers.IO) {
                manager.readCurrentDeviceIds(selectedTarget.packageName)
            }
            renderCurrentIdText()
        }
    }

    private fun renderCurrentIdText() {
        val info = currentIdInfo
        val primary = info?.primaryId
        tvCurrentId.text = if (info?.readable == true && !primary.isNullOrBlank()) {
            val display = if (isIdVisible || primary.length <= 12) {
                primary
            } else {
                "${primary.take(8)}••••${primary.takeLast(4)}"
            }
            "Current: $display\n(tap for details)"
        } else {
            "Current: not readable (tap for details)"
        }
    }

    private fun showCurrentDetailsDialog() {
        val info = currentIdInfo
        val body = if (info == null || !info.readable) {
            info?.errorMessage ?: "Data belum terbaca atau akses root belum diberikan."
        } else {
            buildString {
                appendLine("Package: ${selectedTarget.packageName}")
                appendLine()
                info.values.forEach { (k, v) ->
                    appendLine("$k:")
                    appendLine(v ?: "<not found>")
                    appendLine()
                }
            }.trimEnd()
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Current Device ID Details")
            .setMessage(body)
            .setPositiveButton("OK", null)
            .setNeutralButton("Refresh") { _, _ -> refreshCurrentId() }
            .show()
    }

    private fun runDeviceIdSpoof() {
        val customInput = etCustomId.text.toString().trim()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                manager.applyNewDeviceId(selectedTarget.packageName, customInput.ifEmpty { null })
            }
            showResultDialog(result)
            if (result.success) refreshCurrentId()
        }
    }

    private fun showResultDialog(res: ChangeResult) {
        val title = if (res.success) "Device ID changed successfully" else "Operation failed"
        val body = if (res.success) {
            buildString {
                appendLine("Dir: ${res.targetDir}")
                appendLine("Backup: ${res.backupDir}")
                res.keyLogs.forEach { appendLine(it) }
                appendLine(if (res.verified) "VERIFIED" else "UNVERIFIED")
                appendLine()
                appendLine("New ID:")
                appendLine(res.newId)
                appendLine()
                append("Open the game now.")
            }
        } else {
            res.errorMessage ?: "Unknown error"
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton("OK", null)
            .setNeutralButton("Open Game") { _, _ ->
                val launchIntent = packageManager.getLaunchIntentForPackage(selectedTarget.packageName)
                if (launchIntent != null) startActivity(launchIntent)
            }
            .show()
    }

    private fun ensureStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }
    }
}
