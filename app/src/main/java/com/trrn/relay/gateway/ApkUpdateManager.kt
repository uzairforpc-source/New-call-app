package com.trrn.relay.gateway

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

data class StagedApkInfo(
    val requestId: String,
    val fileName: String,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val apkSizeBytes: Long,
    val sha256: String,
    val currentVersionName: String,
    val currentVersionCode: Long
)

/**
 * Receives chunked APK or GitHub Actions ZIP uploads from the paired iPhone,
 * extracts/verifies that the archive matches this app (`com.trrn.relay`),
 * reports version metadata for iPhone confirmation, and runs a detached root
 * silent install (`pm install -r -d -g`) that survives package replacement.
 */
class ApkUpdateManager(private val context: Context) {

    companion object {
        const val MAX_UPLOAD_BYTES: Long = 150L * 1024L * 1024L
        private const val REMOTE_TMP_APK = "/data/local/tmp/trrn-update.apk"
        private const val REMOTE_INSTALL_LOG = "/data/local/tmp/trrn-install.log"
    }

    private val lock = Any()
    private val stagingDir: File by lazy {
        File(context.cacheDir, "apk_updates").apply { mkdirs() }
    }
    private val uploadTmpFile: File by lazy { File(stagingDir, "upload.tmp") }
    private val stagedApkFile: File by lazy { File(stagingDir, "staged.apk") }

    private var activeRequestId: String? = null
    private var activeFileName: String = "update.apk"
    private var expectedTotalBytes: Long = 0L
    private var expectedSha256: String? = null
    private var receivedBytes: Long = 0L
    private var nextChunkIndex: Int = 0
    private var uploadDigest: MessageDigest? = null
    private var uploadOut: BufferedOutputStream? = null
    private var verifiedStagedInfo: StagedApkInfo? = null

    fun getCurrentAppVersion(): Pair<String, Long> {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val vName = info.versionName ?: "1.0"
            val vCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            vName to vCode
        }.getOrDefault("1.0" to 1L)
    }

    fun beginUpload(
        requestId: String,
        fileName: String,
        totalBytes: Long,
        sha256: String?
    ): Result<Unit> {
        return synchronized(lock) {
            cleanupInternal()
            if (totalBytes <= 0L || totalBytes > MAX_UPLOAD_BYTES) {
                return@synchronized Result.failure(IllegalArgumentException("Invalid file size ($totalBytes bytes). Max 150 MB."))
            }
            val cleanName = File(fileName).name.ifBlank { "update.apk" }
            val lower = cleanName.lowercase()
            if (!lower.endsWith(".apk") && !lower.endsWith(".zip")) {
                return@synchronized Result.failure(IllegalArgumentException("Please select an .apk file or a GitHub Actions .zip bundle."))
            }
            runCatching {
                stagingDir.mkdirs()
                activeRequestId = requestId
                activeFileName = cleanName
                expectedTotalBytes = totalBytes
                expectedSha256 = sha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                receivedBytes = 0L
                nextChunkIndex = 0
                uploadDigest = MessageDigest.getInstance("SHA-256")
                uploadOut = BufferedOutputStream(FileOutputStream(uploadTmpFile, false), 65536)
            }.onFailure {
                cleanupInternal()
            }
        }
    }

    fun appendChunk(chunkIndex: Int, bytes: ByteArray, offset: Int, length: Int): Result<Pair<Long, Long>> {
        return synchronized(lock) {
            val out = uploadOut ?: return@synchronized Result.failure(IllegalStateException("No active APK upload session."))
            if (chunkIndex != nextChunkIndex) {
                return@synchronized Result.failure(IllegalStateException("Out-of-order upload chunk ($chunkIndex vs $nextChunkIndex)."))
            }
            if (length < 0 || offset < 0 || offset + length > bytes.size) {
                return@synchronized Result.failure(IllegalArgumentException("Malformed upload chunk."))
            }
            if (receivedBytes + length > MAX_UPLOAD_BYTES || receivedBytes + length > expectedTotalBytes) {
                cleanupInternal()
                return@synchronized Result.failure(IllegalStateException("Uploaded bytes exceeded declared file size."))
            }
            runCatching {
                if (length > 0) {
                    out.write(bytes, offset, length)
                    uploadDigest?.update(bytes, offset, length)
                    receivedBytes += length.toLong()
                }
                nextChunkIndex++
                receivedBytes to expectedTotalBytes
            }.onFailure {
                cleanupInternal()
            }
        }
    }

    fun finishAndInspect(requestId: String): Result<StagedApkInfo> {
        return synchronized(lock) {
            val out = uploadOut ?: return@synchronized Result.failure(IllegalStateException("Upload session expired or missing."))
            if (activeRequestId != null && activeRequestId != requestId) {
                return@synchronized Result.failure(IllegalStateException("Mismatched upload request ID."))
            }
            runCatching {
                out.flush()
                out.close()
                uploadOut = null

                require(receivedBytes == expectedTotalBytes) {
                    "Incomplete upload ($receivedBytes of $expectedTotalBytes bytes received)."
                }
                val actualUploadSha = uploadDigest?.digest()?.joinToString("") { "%02x".format(it) }.orEmpty()
                expectedSha256?.let { expected ->
                    require(actualUploadSha.equals(expected, ignoreCase = true)) {
                        "File integrity check (SHA-256) failed during transfer."
                    }
                }

                if (stagedApkFile.exists()) stagedApkFile.delete()
                val isZipArchive = activeFileName.lowercase().endsWith(".zip") || startsWithZipMagic(uploadTmpFile)
                if (isZipArchive) {
                    extractApkFromZip(uploadTmpFile, stagedApkFile)
                } else {
                    require(startsWithZipMagic(uploadTmpFile)) {
                        "Selected file is not a valid Android APK package."
                    }
                    uploadTmpFile.copyTo(stagedApkFile, overwrite = true)
                }
                uploadTmpFile.delete()

                val archiveInfo = readPackageArchiveInfo(stagedApkFile)
                    ?: error("Could not inspect Android APK metadata.")
                val pkgName = archiveInfo.packageName.orEmpty()
                require(pkgName == context.packageName) {
                    "Blocked: this APK is '$pkgName'. Only updates for Phone (${context.packageName}) are allowed."
                }

                val vName = archiveInfo.versionName ?: "Unknown"
                val vCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    archiveInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    archiveInfo.versionCode.toLong()
                }
                val (curName, curCode) = getCurrentAppVersion()
                val stagedSha = computeFileSha256(stagedApkFile)
                val info = StagedApkInfo(
                    requestId = requestId,
                    fileName = activeFileName,
                    packageName = pkgName,
                    versionName = vName,
                    versionCode = vCode,
                    apkSizeBytes = stagedApkFile.length(),
                    sha256 = stagedSha,
                    currentVersionName = curName,
                    currentVersionCode = curCode
                )
                verifiedStagedInfo = info
                info
            }.onFailure {
                cleanupInternal()
            }
        }
    }

    fun installStagedApk(requestId: String): Result<StagedApkInfo> {
        return synchronized(lock) {
            val info = verifiedStagedInfo
                ?: return@synchronized Result.failure(IllegalStateException("No verified APK update is staged."))
            if (info.requestId != requestId) {
                return@synchronized Result.failure(IllegalStateException("Staged APK confirmation expired — please re-select the APK."))
            }
            if (!stagedApkFile.exists() || stagedApkFile.length() <= 0L) {
                cleanupInternal()
                return@synchronized Result.failure(IllegalStateException("Staged APK file is missing."))
            }
            if (!RootShell.hasRoot()) {
                return@synchronized Result.failure(IllegalStateException("Root permission is required on Android for silent APK update."))
            }

            runCatching {
                val src = stagedApkFile.absolutePath
                val pkg = context.packageName
                // Stage into /data/local/tmp readable by PackageManagerService, then run detached so app replacement completes cleanly
                val prepCmd = "cp -f \"$src\" \"$REMOTE_TMP_APK\" && chmod 644 \"$REMOTE_TMP_APK\""
                val copied = RootShell.exec(prepCmd, timeoutMs = 10_000L)
                check(copied.ok) { "Could not prepare staged APK in /data/local/tmp via root: ${copied.output}" }

                val detachedScript = buildString {
                    append("nohup sh -c '")
                    append("sleep 1; ")
                    append("pm install -r -d -g \"$REMOTE_TMP_APK\" >\"$REMOTE_INSTALL_LOG\" 2>&1; ")
                    append("RC=\$?; ")
                    append("rm -f \"$REMOTE_TMP_APK\"; ")
                    append("if [ \"\$RC\" -eq 0 ]; then ")
                    append("am start-foreground-service -n $pkg/.gateway.GatewayForegroundService >/dev/null 2>&1 || ")
                    append("am startservice -n $pkg/.gateway.GatewayForegroundService >/dev/null 2>&1 || true; ")
                    append("fi")
                    append("' </dev/null >/dev/null 2>&1 &")
                }
                val launched = RootShell.exec(detachedScript, timeoutMs = 4_000L)
                check(launched.ok) { "Could not launch root APK installer: ${launched.output}" }
                cleanupInternal()
                info
            }
        }
    }

    fun cancel() {
        synchronized(lock) {
            cleanupInternal()
        }
    }

    private fun cleanupInternal() {
        runCatching { uploadOut?.close() }
        uploadOut = null
        uploadDigest = null
        activeRequestId = null
        expectedTotalBytes = 0L
        expectedSha256 = null
        receivedBytes = 0L
        nextChunkIndex = 0
        verifiedStagedInfo = null
        runCatching { if (uploadTmpFile.exists()) uploadTmpFile.delete() }
        runCatching { if (stagedApkFile.exists()) stagedApkFile.delete() }
    }

    private fun startsWithZipMagic(file: File): Boolean {
        if (!file.exists() || file.length() < 4L) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val b = ByteArray(4)
                fis.read(b) == 4 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte()
            }
        }.getOrDefault(false)
    }

    private fun extractApkFromZip(zipFile: File, destApk: File) {
        var extracted = false
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), 65536)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val entryName = entry.name.replace('\\', '/')
                if (!entry.isDirectory &&
                    !entryName.contains("__MACOSX/") &&
                    entryName.lowercase().endsWith(".apk")
                ) {
                    var totalExtracted = 0L
                    BufferedOutputStream(FileOutputStream(destApk, false), 65536).use { out ->
                        val buf = ByteArray(32768)
                        while (true) {
                            val read = zis.read(buf)
                            if (read <= 0) break
                            totalExtracted += read.toLong()
                            require(totalExtracted <= MAX_UPLOAD_BYTES) {
                                "APK inside ZIP exceeds maximum allowed size."
                            }
                            out.write(buf, 0, read)
                        }
                        out.flush()
                    }
                    extracted = true
                    break
                }
                entry = zis.nextEntry
            }
        }
        require(extracted && destApk.exists() && destApk.length() > 0L) {
            "The selected ZIP file does not contain an Android .apk file."
        }
    }

    private fun readPackageArchiveInfo(apkFile: File): PackageInfo? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(0L)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
        }
    }

    private fun computeFileSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(32768)
            while (true) {
                val read = fis.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
