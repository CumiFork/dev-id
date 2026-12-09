package com.example.deviceideditor

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var manager: DeviceIdManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        manager = DeviceIdManager(this)
        ensureStoragePermission()

        findViewById<Button>(R.id.btnChangeId).setOnClickListener {
            runDeviceIdSpoof()
        }

        findViewById<Button>(R.id.btnRestoreBackup).setOnClickListener {
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) { manager.restoreLatestBackup() }
                val msg = if (ok) "Backup terbaru berhasil dipulihkan." else "Gagal memulihkan backup."
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun runDeviceIdSpoof() {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                manager.applyNewDeviceId()
            }
            showResultDialog(result)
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
                val launchIntent = packageManager.getLaunchIntentForPackage(DeviceIdManager.TARGET_PKG)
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
