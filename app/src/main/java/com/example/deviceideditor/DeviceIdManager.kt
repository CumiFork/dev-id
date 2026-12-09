package com.example.deviceideditor

import android.content.Context
import com.topjohnwu.superuser.Shell
import org.json.JSONObject
import org.w3c.dom.Element
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

data class AppTarget(val label: String, val packageName: String) {
    override fun toString(): String = label
}

data class CurrentIdInfo(
    val readable: Boolean,
    val primaryId: String?,
    val values: Map<String, String?>,
    val errorMessage: String? = null
)

data class ChangeResult(
    val success: Boolean,
    val newId: String,
    val targetDir: String,
    val backupDir: String,
    val keyLogs: List<String>,
    val verified: Boolean,
    val errorMessage: String? = null
)

class DeviceIdManager(private val context: Context) {

    companion object {
        val SUPPORTED_TARGETS = listOf(
            AppTarget("Global (com.mobile.legends)", "com.mobile.legends"),
            AppTarget("VNG (com.vng.mlbbvn)", "com.vng.mlbbvn")
        )

        val TARGET_KEYS = listOf(
            "__CachedRealAdvertisingID__",
            "__Java_JsonDeviceID__",
            "JsonDeviceID",
            "__GPSAdId__"
        )

        init {
            Shell.enableVerboseLogging = false
            Shell.setDefaultBuilder(
                Shell.Builder.create()
                    .setTimeout(15)
            )
        }
    }

    private fun resolveDataDir(targetPkg: String): String? {
        val cmd = """
            for d in \
              "/proc/1/root/data/user/0/$targetPkg" \
              "/proc/1/root/data/data/$targetPkg" \
              "/data/user/0/$targetPkg" \
              "/data/data/$targetPkg" \
              /proc/1/root/data/user/*/"$targetPkg" \
              /data/user/*/"$targetPkg"; do
              if [ -d "${'$'}d/shared_prefs" ]; then
                echo "${'$'}d"
                exit 0
              fi
            done
            for d in \
              "/proc/1/root/data/user/0/$targetPkg" \
              "/proc/1/root/data/data/$targetPkg" \
              "/data/user/0/$targetPkg" \
              "/data/data/$targetPkg" \
              /proc/1/root/data/user/*/"$targetPkg" \
              /data/user/*/"$targetPkg"; do
              if [ -d "${'$'}d" ]; then
                echo "${'$'}d"
                exit 0
              fi
            done
        """.trimIndent()
        val res = Shell.cmd(cmd).exec()
        return res.out.firstOrNull { it.isNotBlank() }?.trim()
    }

    private fun resolveOwnerUidGid(dataDir: String, targetPkg: String): String? {
        val statOut = Shell.cmd("stat -L -c '%u:%g' \"$dataDir\" 2>/dev/null").exec()
            .out.firstOrNull()?.trim().orEmpty()
        if (statOut.matches(Regex("^\\d+:\\d+$"))) {
            return statOut
        }

        val lsOut = Shell.cmd("ls -ldn \"$dataDir\" 2>/dev/null").exec()
            .out.firstOrNull()?.trim().orEmpty()
        val tokens = lsOut.split(Regex("\\s+"))
        if (tokens.size >= 4 && tokens[2].all { it.isDigit() } && tokens[3].all { it.isDigit() }) {
            return "${tokens[2]}:${tokens[3]}"
        }

        val dumpOut = Shell.cmd("dumpsys package $targetPkg 2>/dev/null | grep -m1 'userId='").exec()
            .out.firstOrNull()?.trim().orEmpty()
        val uidMatch = Regex("userId=(\\d+)").find(dumpOut)?.groupValues?.getOrNull(1)
        if (!uidMatch.isNullOrEmpty()) {
            return "$uidMatch:$uidMatch"
        }

        return null
    }

    private fun isPackageInstalled(targetPkg: String): Boolean {
        val res = Shell.cmd("pm path \"$targetPkg\" 2>/dev/null").exec()
        return res.out.any { it.startsWith("package:") }
    }

    fun readCurrentDeviceIds(targetPkg: String): CurrentIdInfo {
        if (!Shell.getShell().isRoot) {
            return CurrentIdInfo(false, null, emptyMap(), "Akses root tidak tersedia.")
        }

        val dataDir = resolveDataDir(targetPkg)
            ?: return CurrentIdInfo(
                false, null, emptyMap(),
                if (!isPackageInstalled(targetPkg)) "Aplikasi $targetPkg belum terinstal."
                else "Direktori $targetPkg tidak dapat diakses oleh root shell."
            )

        val prefsDir = "$dataDir/shared_prefs"
        val listFiles = Shell.cmd("ls \"$prefsDir\"/*.xml 2>/dev/null").exec().out
        if (listFiles.isEmpty()) {
            return CurrentIdInfo(false, null, emptyMap(), "Folder shared_prefs $targetPkg belum ada/kosong. Buka game minimal 1x dulu.")
        }

        val tempWorkDir = File(context.cacheDir, "prefs_read").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        val foundValues = linkedMapOf<String, String?>()
        TARGET_KEYS.forEach { foundValues[it] = null }

        for (remoteFilePath in listFiles) {
            val localTemp = File(tempWorkDir, File(remoteFilePath).name)
            Shell.cmd("cp \"$remoteFilePath\" \"${localTemp.absolutePath}\"", "chmod 644 \"${localTemp.absolutePath}\"").exec()
            if (!localTemp.exists()) continue

            try {
                val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(localTemp)
                val stringNodes = doc.getElementsByTagName("string")
                for (i in 0 until stringNodes.length) {
                    val node = stringNodes.item(i) as? Element ?: continue
                    val keyName = node.getAttribute("name")
                    val text = node.textContent.trim()
                    if (keyName in TARGET_KEYS && text.isNotEmpty()) {
                        foundValues[keyName] = text
                    } else if (text.startsWith("{")) {
                        val json = runCatching { JSONObject(text) }.getOrNull() ?: continue
                        for (key in TARGET_KEYS) {
                            if (json.has(key)) {
                                foundValues[key] = json.optString(key)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        tempWorkDir.deleteRecursively()

        val primary = foundValues["JsonDeviceID"]
            ?: foundValues["__Java_JsonDeviceID__"]
            ?: foundValues.values.firstOrNull { !it.isNullOrBlank() }

        return CurrentIdInfo(
            readable = !primary.isNullOrBlank(),
            primaryId = primary,
            values = foundValues,
            errorMessage = if (primary.isNullOrBlank()) "Target key belum ada di shared_prefs." else null
        )
    }

    fun applyNewDeviceId(targetPkg: String, customId: String? = null): ChangeResult {
        if (!Shell.getShell().isRoot) {
            return ChangeResult(false, "", "", "", emptyList(), false, "Akses root ditolak / tidak tersedia.")
        }

        val newId = customId?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
        val dataDir = resolveDataDir(targetPkg)
            ?: return ChangeResult(
                false, newId, "", "", emptyList(), false,
                if (!isPackageInstalled(targetPkg)) "Aplikasi $targetPkg belum terinstal."
                else "Direktori $targetPkg tidak ditemukan (coba buka game 1x terlebih dahulu)."
            )

        val prefsDir = "$dataDir/shared_prefs"
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val backupDir = "/storage/emulated/0/MLBackups/$targetPkg/$timestamp"

        Shell.cmd("am force-stop $targetPkg").exec()

        val hasPrefs = Shell.cmd("[ -d \"$prefsDir\" ] && echo ok").exec().out.firstOrNull() == "ok"
        if (!hasPrefs) {
            return ChangeResult(false, newId, dataDir, backupDir, emptyList(), false, "Folder shared_prefs belum ada. Buka game 1x terlebih dahulu.")
        }

        val ownerUidGid = resolveOwnerUidGid(dataDir, targetPkg)
            ?: return ChangeResult(false, newId, dataDir, backupDir, emptyList(), false, "Gagal membaca UID:GID untuk $dataDir.")

        val backupCmd = Shell.cmd(
            "mkdir -p \"$backupDir\"",
            "cp -af \"$prefsDir\" \"$backupDir/\""
        ).exec()
        if (!backupCmd.isSuccess) {
            return ChangeResult(false, newId, dataDir, backupDir, emptyList(), false, "Gagal membuat backup ke $backupDir")
        }

        val listFiles = Shell.cmd("ls \"$prefsDir\"/*.xml 2>/dev/null").exec().out
        val tempWorkDir = File(context.cacheDir, "prefs_work").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        val updatedKeys = mutableSetOf<String>()
        val modifiedFiles = mutableListOf<String>()

        for (remoteFilePath in listFiles) {
            val fileName = File(remoteFilePath).name
            val localTemp = File(tempWorkDir, fileName)

            Shell.cmd("cp \"$remoteFilePath\" \"${localTemp.absolutePath}\"", "chmod 644 \"${localTemp.absolutePath}\"").exec()
            if (!localTemp.exists()) continue

            val changedInFile = patchXmlFile(localTemp, newId, updatedKeys)
            if (changedInFile) {
                val pushRes = Shell.cmd(
                    "cp \"${localTemp.absolutePath}\" \"$remoteFilePath\"",
                    "chown $ownerUidGid \"$remoteFilePath\"",
                    "chmod 660 \"$remoteFilePath\"",
                    "restorecon \"$remoteFilePath\" 2>/dev/null || true"
                ).exec()
                if (pushRes.isSuccess) {
                    modifiedFiles.add(remoteFilePath)
                }
            }
        }

        val verifiedKeys = verifyOnDisk(modifiedFiles, newId, tempWorkDir)
        tempWorkDir.deleteRecursively()

        val keyLogs = TARGET_KEYS.map { key ->
            when {
                verifiedKeys.contains(key) -> "ok $key"
                updatedKeys.contains(key) -> "write_ok_unverified $key"
                else -> "not_found $key"
            }
        }

        val allFoundVerified = updatedKeys.isNotEmpty() && verifiedKeys.containsAll(updatedKeys)

        return ChangeResult(
            success = updatedKeys.isNotEmpty(),
            newId = newId,
            targetDir = dataDir,
            backupDir = backupDir,
            keyLogs = keyLogs,
            verified = allFoundVerified,
            errorMessage = if (updatedKeys.isEmpty()) "Tidak ada target key yang ditemukan di shared_prefs." else null
        )
    }

    private fun patchXmlFile(xmlFile: File, newId: String, updatedKeys: MutableSet<String>): Boolean {
        return try {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
            doc.documentElement.normalize()

            var isModified = false
            val stringNodes = doc.getElementsByTagName("string")

            for (i in 0 until stringNodes.length) {
                val node = stringNodes.item(i) as? Element ?: continue
                val keyName = node.getAttribute("name")

                if (keyName in TARGET_KEYS) {
                    node.textContent = newId
                    updatedKeys.add(keyName)
                    isModified = true
                } else if (node.textContent.trim().startsWith("{")) {
                    isModified = patchEmbeddedJson(node, newId, updatedKeys) || isModified
                }
            }

            if (isModified) {
                val transformer = TransformerFactory.newInstance().newTransformer().apply {
                    setOutputProperty(OutputKeys.INDENT, "yes")
                    setOutputProperty(OutputKeys.ENCODING, "utf-8")
                }
                transformer.transform(DOMSource(doc), StreamResult(xmlFile))
            }
            isModified
        } catch (e: Exception) {
            false
        }
    }

    private fun patchEmbeddedJson(node: Element, newId: String, updatedKeys: MutableSet<String>): Boolean {
        return try {
            val json = JSONObject(node.textContent)
            var changed = false
            for (key in TARGET_KEYS) {
                if (json.has(key)) {
                    json.put(key, newId)
                    updatedKeys.add(key)
                    changed = true
                }
            }
            if (changed) {
                node.textContent = json.toString()
            }
            changed
        } catch (e: Exception) {
            false
        }
    }

    private fun verifyOnDisk(
        remoteFiles: List<String>,
        expectedId: String,
        tempDir: File
    ): Set<String> {
        val verified = mutableSetOf<String>()
        for (remotePath in remoteFiles) {
            val checkFile = File(tempDir, "verify_${File(remotePath).name}")
            Shell.cmd("cp \"$remotePath\" \"${checkFile.absolutePath}\"", "chmod 644 \"${checkFile.absolutePath}\"").exec()
            if (!checkFile.exists()) continue

            try {
                val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(checkFile)
                val stringNodes = doc.getElementsByTagName("string")
                for (i in 0 until stringNodes.length) {
                    val node = stringNodes.item(i) as? Element ?: continue
                    val keyName = node.getAttribute("name")
                    if (keyName in TARGET_KEYS && node.textContent.trim() == expectedId) {
                        verified.add(keyName)
                    } else if (node.textContent.trim().startsWith("{")) {
                        val json = runCatching { JSONObject(node.textContent) }.getOrNull() ?: continue
                        for (key in TARGET_KEYS) {
                            if (json.optString(key) == expectedId) verified.add(key)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return verified
    }

    fun restoreLatestBackup(targetPkg: String): Boolean {
        val dataDir = resolveDataDir(targetPkg) ?: return false
        val backupRoot = "/storage/emulated/0/MLBackups/$targetPkg"
        val latest = Shell.cmd("ls -1t \"$backupRoot\" | head -n 1").exec().out.firstOrNull()?.trim() ?: return false
        if (latest.isEmpty()) return false

        val uid = resolveOwnerUidGid(dataDir, targetPkg) ?: return false
        Shell.cmd("am force-stop $targetPkg").exec()

        val res = Shell.cmd(
            "cp -af \"$backupRoot/$latest/shared_prefs/.\" \"$dataDir/shared_prefs/\"",
            "chown -R $uid \"$dataDir/shared_prefs\"",
            "chmod 771 \"$dataDir/shared_prefs\"",
            "chmod 660 \"$dataDir/shared_prefs\"/*.xml",
            "restorecon -R \"$dataDir/shared_prefs\" 2>/dev/null || true"
        ).exec()
        return res.isSuccess
    }
}
