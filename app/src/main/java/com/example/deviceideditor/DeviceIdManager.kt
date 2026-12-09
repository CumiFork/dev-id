package com.example.deviceideditor

import android.content.Context
import com.topjohnwu.superuser.Shell
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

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

        private val STRING_TAG_REGEX = Regex(
            """<string\s+name="([^"]+)"\s*>([\s\S]*?)</string>"""
        )

        init {
            Shell.enableVerboseLogging = false
            Shell.setDefaultBuilder(
                Shell.Builder.create()
                    .setTimeout(15)
            )
        }
    }

    private fun randomHex(length: Int): String {
        val chars = "0123456789abcdef"
        val rnd = SecureRandom()
        return buildString(length) {
            repeat(length) { append(chars[rnd.nextInt(chars.length)]) }
        }
    }

    private fun safeUrlDecode(input: String): String {
        return try {
            URLDecoder.decode(input.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            input
        }
    }

    private fun unityUrlEncode(input: String): String {
        return URLEncoder.encode(input, "UTF-8").replace("+", "%20")
    }

    private fun resolveDataDir(targetPkg: String): String? {
        val cmd = """
            for d in \
              "/proc/1/root/data/data/$targetPkg" \
              "/proc/1/root/data/user/0/$targetPkg" \
              "/data/user/0/$targetPkg" \
              "/data/data/$targetPkg" \
              /proc/1/root/data/user/*/"$targetPkg" \
              /data/user/*/"$targetPkg"; do
              if [ -d "${'$'}d/shared_prefs" ]; then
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
        if (statOut.matches(Regex("^\\d+:\\d+$"))) return statOut

        val lsOut = Shell.cmd("ls -ldn \"$dataDir\" 2>/dev/null").exec()
            .out.firstOrNull()?.trim().orEmpty()
        val tokens = lsOut.split(Regex("\\s+"))
        if (tokens.size >= 4 && tokens[2].all { it.isDigit() } && tokens[3].all { it.isDigit() }) {
            return "${tokens[2]}:${tokens[3]}"
        }

        val dumpOut = Shell.cmd("dumpsys package $targetPkg 2>/dev/null | grep -m1 'userId='").exec()
            .out.firstOrNull()?.trim().orEmpty()
        val uidMatch = Regex("userId=(\\d+)").find(dumpOut)?.groupValues?.getOrNull(1)
        if (!uidMatch.isNullOrEmpty()) return "$uidMatch:$uidMatch"

        return null
    }

    private fun isPackageInstalled(targetPkg: String): Boolean {
        val res = Shell.cmd("pm path \"$targetPkg\" 2>/dev/null").exec()
        return res.out.any { it.startsWith("package:") }
    }

    fun readCurrentDeviceIds(targetPkg: String): CurrentIdInfo {
        if (!Shell.getShell().isRoot) {
            return CurrentIdInfo(false, null, emptyMap(), "Akses root tidak tersedia. Aktifkan di KernelSU Manager.")
        }

        val dataDir = resolveDataDir(targetPkg)
            ?: return CurrentIdInfo(
                false, null, emptyMap(),
                if (!isPackageInstalled(targetPkg)) "Aplikasi $targetPkg belum terinstal."
                else "Direktori $targetPkg tidak dapat diakses."
            )

        val prefsDir = "$dataDir/shared_prefs"
        val listFiles = Shell.cmd("ls \"$prefsDir\"/*.xml 2>/dev/null").exec().out
        if (listFiles.isEmpty()) {
            return CurrentIdInfo(false, null, emptyMap(), "Folder shared_prefs $targetPkg kosong.")
        }

        val tempWorkDir = File(context.cacheDir, "prefs_read").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        val foundValues = linkedMapOf<String, String?>()
        TARGET_KEYS.forEach { foundValues[it] = null }

        for (remoteFilePath in listFiles) {
            val localTemp = File(tempWorkDir, File(remoteFilePath).name)
            Shell.cmd("cat \"$remoteFilePath\" > \"${localTemp.absolutePath}\"").exec()
            if (!localTemp.exists() || localTemp.length() == 0L) continue

            val content = runCatching { localTemp.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            STRING_TAG_REGEX.findAll(content).forEach { match ->
                val decodedKey = safeUrlDecode(match.groupValues[1])
                val decodedText = safeUrlDecode(match.groupValues[2].trim())
                if (decodedKey in TARGET_KEYS && decodedText.isNotEmpty()) {
                    foundValues[decodedKey] = decodedText
                } else if (decodedText.startsWith("{")) {
                    val json = runCatching { JSONObject(decodedText) }.getOrNull()
                    if (json != null) {
                        for (key in TARGET_KEYS) {
                            if (json.has(key)) foundValues[key] = json.optString(key)
                        }
                    }
                }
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
            return ChangeResult(false, "", "", "", emptyList(), false, "Akses root ditolak / belum diizinkan di KernelSU Manager.")
        }

        val cleanCustom = customId?.trim()?.takeIf { it.isNotEmpty() }
        val adUuid = if (cleanCustom != null && cleanCustom.length <= 40) cleanCustom else UUID.randomUUID().toString()
        val deviceId84 = cleanCustom ?: (randomHex(32) + randomHex(16) + adUuid)

        val expectedMap = mapOf(
            "__CachedRealAdvertisingID__" to adUuid,
            "__GPSAdId__" to adUuid,
            "__Java_JsonDeviceID__" to deviceId84,
            "JsonDeviceID" to deviceId84
        )

        val dataDir = resolveDataDir(targetPkg)
            ?: return ChangeResult(
                false, deviceId84, "", "", emptyList(), false,
                if (!isPackageInstalled(targetPkg)) "Aplikasi $targetPkg belum terinstal."
                else "Direktori $targetPkg tidak ditemukan."
            )

        val prefsDir = "$dataDir/shared_prefs"
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val backupDir = "/storage/emulated/0/MLBackups/$targetPkg/$timestamp"

        Shell.cmd("am force-stop $targetPkg", "pkill -f $targetPkg 2>/dev/null || true").exec()

        val ownerUidGid = resolveOwnerUidGid(dataDir, targetPkg)
            ?: return ChangeResult(false, deviceId84, dataDir, backupDir, emptyList(), false, "Gagal membaca UID:GID untuk $dataDir.")

        // Pakai cp -rf (bukan -af) agar tidak gagal saat menyalin ke /storage/emulated/0 (FUSE)
        val backupCmd = Shell.cmd(
            "mkdir -p \"$backupDir\"",
            "cp -rf \"$prefsDir\" \"$backupDir/\""
        ).exec()
        val backupOk = Shell.cmd("[ -d \"$backupDir/shared_prefs\" ] && echo ok").exec().out.firstOrNull() == "ok"
        if (!backupOk) {
            val err = backupCmd.err.joinToString("\n")
            return ChangeResult(false, deviceId84, dataDir, backupDir, emptyList(), false, "Gagal backup ke $backupDir\n$err")
        }

        val listFiles = Shell.cmd("ls \"$prefsDir\"/*.xml 2>/dev/null").exec().out
        if (listFiles.isEmpty()) {
            return ChangeResult(false, deviceId84, dataDir, backupDir, emptyList(), false, "Tidak ada file XML di $prefsDir")
        }

        val tempWorkDir = File(context.cacheDir, "prefs_work").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        val updatedKeys = mutableSetOf<String>()
        val modifiedFiles = mutableListOf<String>()
        val writeErrors = mutableListOf<String>()

        for (remoteFilePath in listFiles) {
            val localTemp = File(tempWorkDir, File(remoteFilePath).name)
            Shell.cmd("cat \"$remoteFilePath\" > \"${localTemp.absolutePath}\"").exec()
            if (!localTemp.exists() || localTemp.length() == 0L) continue

            val changedInFile = patchXmlTextFile(localTemp, expectedMap, updatedKeys)
            if (changedInFile) {
                val pushRes = Shell.cmd(
                    "cat \"${localTemp.absolutePath}\" > \"$remoteFilePath\"",
                    "chown $ownerUidGid \"$remoteFilePath\"",
                    "chmod 660 \"$remoteFilePath\"",
                    "restorecon \"${remoteFilePath.removePrefix("/proc/1/root")}\" 2>/dev/null || true"
                ).exec()
                if (pushRes.isSuccess) {
                    modifiedFiles.add(remoteFilePath)
                } else {
                    writeErrors.add("${File(remoteFilePath).name}: ${pushRes.err.joinToString(" ")}")
                }
            }
        }

        val verifiedKeys = verifyOnDisk(modifiedFiles, expectedMap, tempWorkDir)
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
            success = modifiedFiles.isNotEmpty() && updatedKeys.isNotEmpty(),
            newId = deviceId84,
            targetDir = dataDir,
            backupDir = backupDir,
            keyLogs = keyLogs,
            verified = allFoundVerified,
            errorMessage = when {
                writeErrors.isNotEmpty() -> "Gagal menulis file:\n${writeErrors.joinToString("\n")}"
                updatedKeys.isEmpty() -> "Tidak ada target key yang ditemukan di shared_prefs."
                else -> null
            }
        )
    }

    private fun patchXmlTextFile(
        xmlFile: File,
        expectedMap: Map<String, String>,
        updatedKeys: MutableSet<String>
    ): Boolean {
        val original = runCatching { xmlFile.readText(Charsets.UTF_8) }.getOrNull() ?: return false
        var isModified = false

        val patched = STRING_TAG_REGEX.replace(original) { match ->
            val rawKeyAttr = match.groupValues[1]
            val rawInner = match.groupValues[2]
            val decodedKey = safeUrlDecode(rawKeyAttr)
            val trimmedRaw = rawInner.trim()
            val decodedText = safeUrlDecode(trimmedRaw)

            val targetValue = expectedMap[decodedKey]
            if (targetValue != null) {
                val wasEncoded = trimmedRaw != decodedText
                val encodedVal = if (wasEncoded) unityUrlEncode(targetValue) else targetValue
                updatedKeys.add(decodedKey)
                isModified = true
                "<string name=\"$rawKeyAttr\">$encodedVal</string>"
            } else if (decodedText.startsWith("{")) {
                val wasEncoded = trimmedRaw != decodedText
                val patchedJson = patchJsonText(decodedText, expectedMap, updatedKeys)
                if (patchedJson != null) {
                    val encodedJson = if (wasEncoded) unityUrlEncode(patchedJson) else patchedJson
                    isModified = true
                    "<string name=\"$rawKeyAttr\">$encodedJson</string>"
                } else {
                    match.value
                }
            } else {
                match.value
            }
        }

        if (isModified) {
            xmlFile.writeText(patched, Charsets.UTF_8)
        }
        return isModified
    }

    private fun patchJsonText(
        jsonText: String,
        expectedMap: Map<String, String>,
        updatedKeys: MutableSet<String>
    ): String? {
        return try {
            val json = JSONObject(jsonText)
            var changed = false
            for ((key, value) in expectedMap) {
                if (json.has(key)) {
                    json.put(key, value)
                    updatedKeys.add(key)
                    changed = true
                }
            }
            if (changed) json.toString() else null
        } catch (_: Exception) {
            null
        }
    }

    private fun verifyOnDisk(
        remoteFiles: List<String>,
        expectedMap: Map<String, String>,
        tempDir: File
    ): Set<String> {
        val verified = mutableSetOf<String>()
        for (remotePath in remoteFiles) {
            val checkFile = File(tempDir, "verify_${File(remotePath).name}")
            Shell.cmd("cat \"$remotePath\" > \"${checkFile.absolutePath}\"").exec()
            if (!checkFile.exists() || checkFile.length() == 0L) continue

            val content = runCatching { checkFile.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            STRING_TAG_REGEX.findAll(content).forEach { match ->
                val decodedKey = safeUrlDecode(match.groupValues[1])
                val decodedText = safeUrlDecode(match.groupValues[2].trim())
                val expected = expectedMap[decodedKey]
                if (expected != null && decodedText == expected) {
                    verified.add(decodedKey)
                } else if (decodedText.startsWith("{")) {
                    val json = runCatching { JSONObject(decodedText) }.getOrNull()
                    if (json != null) {
                        for ((k, v) in expectedMap) {
                            if (json.optString(k) == v) verified.add(k)
                        }
                    }
                }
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
        Shell.cmd("am force-stop $targetPkg", "pkill -f $targetPkg 2>/dev/null || true").exec()

        val res = Shell.cmd(
            "cp -rf \"$backupRoot/$latest/shared_prefs/.\" \"$dataDir/shared_prefs/\"",
            "chown -R $uid \"$dataDir/shared_prefs\"",
            "chmod 771 \"$dataDir/shared_prefs\"",
            "chmod 660 \"$dataDir/shared_prefs\"/*.xml",
            "restorecon -R \"${dataDir.removePrefix("/proc/1/root")}/shared_prefs\" 2>/dev/null || true"
        ).exec()
        return res.isSuccess
    }
}
