package io.voltset.sm8850

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import io.voltset.sm8850.core.ReleaseAsset
import io.voltset.sm8850.core.ReleaseUpdateInfo
import io.voltset.sm8850.core.ReleaseUpdateParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Privacy-respecting GitHub Release checker and verified APK updater.
 * Only sends read-only GET requests to official GitHub endpoints without uploading device data.
 */
internal class UpdateManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val updatesDir = File(appContext.cacheDir, "updates")

    var autoCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_CHECK, value).apply()
        }

    var lastCheckedMs: Long?
        get() = if (prefs.contains(KEY_LAST_CHECKED_MS)) prefs.getLong(KEY_LAST_CHECKED_MS, 0L) else null
        private set(value) {
            prefs.edit().apply {
                if (value == null) remove(KEY_LAST_CHECKED_MS) else putLong(KEY_LAST_CHECKED_MS, value)
            }.apply()
        }

    var dismissedTag: String?
        get() = prefs.getString(KEY_DISMISSED_TAG, null)
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) remove(KEY_DISMISSED_TAG) else putString(KEY_DISMISSED_TAG, value)
            }.apply()
        }

    fun shouldAutoCheck(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!autoCheckEnabled) return false
        val last = lastCheckedMs ?: return true
        return nowMs - last >= AUTO_CHECK_COOLDOWN_MS || nowMs < last
    }

    fun currentVersionName(): String = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
    }.getOrNull().orEmpty()

    suspend fun checkLatestRelease(nowMs: Long = System.currentTimeMillis()): Result<ReleaseUpdateInfo> =
        withContext(Dispatchers.IO) {
            runCatching {
                val conn = openGitHubConnection(ReleaseUpdateParser.LATEST_RELEASE_API_URL)
                try {
                    val code = conn.responseCode
                    if (code == 403 || code == 429) {
                        error("GitHub API 请求频率受限（HTTP $code），请稍后再试")
                    }
                    if (code != HttpURLConnection.HTTP_OK) {
                        error("检查更新失败（HTTP $code）")
                    }
                    val body = conn.inputStream.use { input ->
                        readUtf8Limited(input, MAX_API_RESPONSE_BYTES)
                    }
                    val info = ReleaseUpdateParser.parseGitHubRelease(body, currentVersionName())
                    lastCheckedMs = nowMs
                    info
                } finally {
                    conn.disconnect()
                }
            }
        }

    suspend fun downloadAndVerifyApk(
        asset: ReleaseAsset,
        tagName: String,
        onProgress: (Int?) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val safeTag = tagName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val finalFile = File(updatesDir, "VoltSet-$safeTag.apk")
        val tmpFile = File(updatesDir, "VoltSet-$safeTag.apk.tmp")
        try {
            if (!ReleaseUpdateParser.isTrustedReleaseUrl(asset.downloadUrl)) {
                error("下载地址不在受信任的 GitHub 域名白名单内")
            }
            if (!updatesDir.exists() && !updatesDir.mkdirs()) {
                error("无法创建更新缓存目录")
            }
            updatesDir.listFiles()?.forEach { child ->
                if (child.isFile && child != finalFile && (child.name.endsWith(".apk") || child.name.endsWith(".tmp"))) {
                    child.delete()
                }
            }
            if (tmpFile.exists()) tmpFile.delete()

            val digest = MessageDigest.getInstance("SHA-256")
            var totalRead = 0L
            val conn = openTrustedWithRedirects(asset.downloadUrl)
            try {
                val expectedBytes = conn.contentLengthLong.takeIf { it > 0L } ?: asset.sizeBytes.takeIf { it > 0L }
                onProgress(if (expectedBytes != null) 0 else null)
                conn.inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        var lastPct = -1
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            totalRead += n
                            if (totalRead > MAX_APK_BYTES) {
                                error("安装包体积超过安全上限（64 MiB）")
                            }
                            digest.update(buf, 0, n)
                            output.write(buf, 0, n)
                            if (expectedBytes != null && expectedBytes > 0L) {
                                val pct = ((totalRead * 100L) / expectedBytes).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        output.fd.sync()
                    }
                }
            } finally {
                conn.disconnect()
            }

            if (totalRead <= 0L) error("下载的 APK 文件为空")
            val actualSha256 = digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
            if (asset.sha256 != null && !actualSha256.equals(asset.sha256, ignoreCase = true)) {
                error("安装包 SHA-256 校验不匹配，已放弃安装")
            }

            if (finalFile.exists()) finalFile.delete()
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }

            verifyApkSignature(finalFile)
            onProgress(100)
            Result.success(finalFile)
        } catch (e: kotlinx.coroutines.CancellationException) {
            tmpFile.delete()
            throw e
        } catch (e: Exception) {
            tmpFile.delete()
            if (finalFile.exists() && e.message?.contains("签名") == true) {
                finalFile.delete()
            }
            Result.failure(e)
        }
    }

    fun canRequestPackageInstalls(): Boolean =
        appContext.packageManager.canRequestPackageInstalls()

    fun createInstallIntent(apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            apkFile,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun createUnknownSourcesIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${appContext.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun createOpenUrlIntent(url: String): Intent? {
        if (!ReleaseUpdateParser.isTrustedReleaseUrl(url)) return null
        return Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun existingApkForTag(tagName: String): File? {
        val safeTag = tagName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(updatesDir, "VoltSet-$safeTag.apk").takeIf { it.isFile && it.length() > 0L }
    }

    private fun verifyApkSignature(apkFile: File) {
        val pm = appContext.packageManager
        val installed = getInstalledPackageInfoWithCerts(pm)
        val archive = getArchivePackageInfoWithCerts(pm, apkFile.absolutePath)
            ?: run {
                apkFile.delete()
                error("无法解析下载的 APK 安装包")
            }
        if (archive.packageName != appContext.packageName) {
            apkFile.delete()
            error("安装包应用包名不匹配（${archive.packageName}），已阻止安装")
        }
        val installedCerts = extractCertDigests(installed)
        val archiveCerts = extractCertDigests(archive)
        if (installedCerts.isEmpty() || archiveCerts.isEmpty() || installedCerts != archiveCerts) {
            apkFile.delete()
            error("安装包签名证书与当前应用不一致，已阻止覆盖安装")
        }
    }

    private fun getInstalledPackageInfoWithCerts(pm: PackageManager): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(
                appContext.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(appContext.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }

    private fun getArchivePackageInfoWithCerts(pm: PackageManager, path: String): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                path,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES)
        }

    private fun extractCertDigests(info: PackageInfo): Set<String> {
        val signingInfo = info.signingInfo ?: return emptySet()
        val sigs = if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
        } else {
            signingInfo.signingCertificateHistory
        } ?: return emptySet()
        return sigs.map { sig ->
            val sha = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
            sha.joinToString("") { "%02x".format(Locale.US, it) }
        }.toSet()
    }

    private fun openGitHubConnection(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "VoltSet")
        }

    private fun openTrustedWithRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (!ReleaseUpdateParser.isTrustedReleaseUrl(currentUrl)) {
                error("重定向地址不在受信任的 GitHub 域名白名单内")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                useCaches = false
                setRequestProperty("User-Agent", "VoltSet")
            }
            val code = conn.responseCode
            if (code in REDIRECT_CODES) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) error("下载重定向缺少 Location 头")
                currentUrl = URL(URL(currentUrl), loc).toString()
                continue
            }
            if (code == 403 || code == 429) {
                conn.disconnect()
                error("GitHub 下载受限（HTTP $code），请稍后再试")
            }
            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect()
                error("下载 APK 失败（HTTP $code）")
            }
            return conn
        }
        error("下载重定向次数过多")
    }

    private fun readUtf8Limited(input: java.io.InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) error("GitHub API 响应体积超出预期")
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object {
        private const val PREFS_NAME = "voltset_update_prefs"
        private const val KEY_AUTO_CHECK = "auto_check_enabled"
        private const val KEY_LAST_CHECKED_MS = "last_checked_ms"
        private const val KEY_DISMISSED_TAG = "dismissed_tag"
        private const val AUTO_CHECK_COOLDOWN_MS = 24L * 60L * 60L * 1000L
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val DOWNLOAD_READ_TIMEOUT_MS = 20_000
        private const val MAX_API_RESPONSE_BYTES = 512 * 1024
        private const val MAX_APK_BYTES = 64 * 1024 * 1024L
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
