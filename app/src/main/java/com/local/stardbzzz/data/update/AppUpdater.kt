package com.local.stardbzzz.data.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.local.stardbzzz.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class ReleaseInfo(
    val tagName: String,
    val notes: String,
    val apkUrl: String,
    val apkSize: Long,
    val apkSha256: String?,
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class Available(val release: ReleaseInfo) : UpdateState
    data class Downloading(val release: ReleaseInfo, val downloadedBytes: Long, val totalBytes: Long) : UpdateState
    data class ReadyToInstall(val release: ReleaseInfo, val apk: File) : UpdateState
}

/**
 * Checks GitHub Releases for a newer CI build and downloads its APK.
 * Builds are compared by the tag's version (vX.Y.Z, see AppVersion) against BuildConfig.VERSION_NAME.
 */
class AppUpdater(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("app_update", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Separate client: the stardb client injects session cookies and auth headers.
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val directProbeClient = client.newBuilder()
        .connectTimeout(DirectProbeTimeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(DirectProbeTimeoutSeconds, TimeUnit.SECONDS)
        .build()
    private var downloadJob: Job? = null
    @Volatile private var downloadCall: Call? = null

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    val currentVersionName: String = BuildConfig.VERSION_NAME

    /** Silent check, at most once per day; failures are ignored. */
    fun checkAutomatically() {
        val lastCheck = prefs.getLong(KeyLastCheck, 0L)
        val now = System.currentTimeMillis()
        if (now >= lastCheck && now - lastCheck < AutoCheckIntervalMillis) return
        if (_state.value != UpdateState.Idle) return
        // Count failed attempts too, so an offline device doesn't retry on every launch.
        prefs.edit().putLong(KeyLastCheck, now).apply()

        scope.launch {
            val release = runCatching { fetchLatestRelease() }.getOrNull() ?: return@launch
            if (AppVersion.isNewer(release.tagName, BuildConfig.VERSION_NAME) &&
                release.tagName != prefs.getString(KeyIgnoredTag, null)
            ) {
                _state.compareAndSet(UpdateState.Idle, UpdateState.Available(release))
            }
        }
    }

    /** User-initiated check: always reports a result, and ignores the "skip this version" choice. */
    fun checkManually() {
        if (!_state.compareAndSet(UpdateState.Idle, UpdateState.Checking)) return

        scope.launch {
            try {
                val release = fetchLatestRelease()
                prefs.edit().putLong(KeyLastCheck, System.currentTimeMillis()).apply()
                if (AppVersion.isNewer(release.tagName, BuildConfig.VERSION_NAME)) {
                    _state.value = UpdateState.Available(release)
                } else {
                    _state.value = UpdateState.Idle
                    _messages.tryEmit("已是最新版本（$currentVersionName）")
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                _state.value = UpdateState.Idle
                _messages.tryEmit("检查更新失败：${failure.message ?: failure.javaClass.simpleName}")
            }
        }
    }

    fun postpone() {
        _state.value = UpdateState.Idle
    }

    fun ignore(release: ReleaseInfo) {
        prefs.edit().putString(KeyIgnoredTag, release.tagName).apply()
        _state.value = UpdateState.Idle
    }

    fun download(release: ReleaseInfo) {
        if (downloadJob?.isActive == true) return
        _state.value = UpdateState.Downloading(release, 0L, release.apkSize)
        downloadJob = scope.launch {
            try {
                val apk = downloadApk(release)
                // Only advance if the user hasn't cancelled in the meantime.
                _state.update { current ->
                    if (current is UpdateState.Downloading && current.release == release) {
                        UpdateState.ReadyToInstall(release, apk)
                    } else {
                        current
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                ensureActive() // cancelDownload() surfaces as an IOException from the cancelled call; stay quiet
                _state.value = UpdateState.Idle
                _messages.tryEmit("下载失败：${failure.message ?: failure.javaClass.simpleName}")
            }
        }
    }

    fun cancelDownload() {
        // Cancel the job first so the IOException from the interrupted call is seen as a cancellation.
        // Job.cancel() alone can't interrupt a blocking OkHttp read; cancelling the call does.
        downloadJob?.cancel()
        downloadCall?.cancel()
        downloadJob = null
        _state.value = UpdateState.Idle
    }

    fun dismissInstall() {
        _state.value = UpdateState.Idle
    }

    fun canInstallPackages(): Boolean = appContext.packageManager.canRequestPackageInstalls()

    fun unknownSourcesSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${appContext.packageName}"))

    fun installIntent(apk: File): Intent {
        val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.updates", apk)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /**
     * The manifest CI attaches to every release, served like any release download; api.github.com allows
     * 60 requests an hour per IP without login, which shared mobile-network IPs often use up (HTTP 403).
     * Releases from before the manifest existed fall back to the API.
     */
    private suspend fun fetchLatestRelease(): ReleaseInfo = withContext(Dispatchers.IO) {
        try {
            fetchUpdateManifest(ProxyUpdateManifestUrl, ProxyRepository)
                ?: fetchFromApi(ProxyLatestReleaseUrl, useProxy = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            fetchUpdateManifest(UpdateManifestUrl, Repository)
                ?: fetchFromApi(LatestReleaseUrl, useProxy = false)
        }
    }

    private fun fetchUpdateManifest(manifestUrl: String, repository: String): ReleaseInfo? {
        val request = Request.Builder()
            .url(manifestUrl)
            .header("User-Agent", "zzz-achievement/$currentVersionName")
            .build()
        val body = client.newCall(request).execute().use { response ->
            when {
                response.code == 404 -> return null
                !response.isSuccessful -> throw IOException("HTTP ${response.code}")
            }
            response.body?.string() ?: throw IOException("响应为空")
        }
        return parseUpdateManifest(body, repository)
    }

    private fun fetchFromApi(apiUrl: String, useProxy: Boolean): ReleaseInfo {
        val request = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "zzz-achievement/$currentVersionName")
            .build()
        val body = client.newCall(request).execute().use { response ->
            when {
                response.code == 404 -> throw IOException("还没有发布版本")
                (response.code == 403 || response.code == 429) && response.header("x-ratelimit-remaining") == "0" ->
                    throw IOException("GitHub 访问次数已用完（同一网络每小时 60 次），请过一会儿再试")
                !response.isSuccessful -> throw IOException("HTTP ${response.code}")
            }
            response.body?.string() ?: throw IOException("响应为空")
        }
        return parseRelease(JSONObject(body), useProxy)
    }

    private fun parseRelease(json: JSONObject, useProxy: Boolean): ReleaseInfo {
        val tagName = json.getString("tag_name")
        checkVersion(tagName)
        val assets = json.optJSONArray("assets")
        val apkAsset = (0 until (assets?.length() ?: 0))
            .map { assets!!.getJSONObject(it) }
            .firstOrNull { it.optString("name").endsWith(".apk", ignoreCase = true) }
            ?: throw IOException("$tagName 没有 APK 文件")
        val digest = apkAsset.stringOrEmpty("digest")
        val rawUrl = apkAsset.getString("browser_download_url")
        val apkUrl = if (useProxy && rawUrl.startsWith("https://github.com/")) {
            ProxyGithubPrefix + rawUrl.removePrefix("https://github.com/")
        } else {
            rawUrl
        }
        return ReleaseInfo(
            tagName = tagName,
            notes = json.stringOrEmpty("body").trim(),
            apkUrl = apkUrl,
            apkSize = apkAsset.optLong("size", -1L),
            apkSha256 = digest.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase(),
        )
    }

    private suspend fun downloadApk(release: ReleaseInfo): File = withContext(Dispatchers.IO) {
        val dir = File(appContext.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, "zzz-achievement-${release.tagName}.apk")
        // Unique per attempt so a cancelled download's cleanup can't delete a newer one's file.
        val partial = File.createTempFile("download-", ".part", dir)

        try {
            val directUrl = toDirectGithubUrl(release.apkUrl)
            if (directUrl == null) {
                downloadToPartial(release, release.apkUrl, partial, abortIfSlowProxy = false, directProbe = false)
            } else {
                try {
                    downloadToPartial(release, release.apkUrl, partial, abortIfSlowProxy = true, directProbe = false)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: ProxySlowException) {
                    // Keep already-downloaded bytes and resume from GitHub directly; if GitHub is unreachable (no VPN),
                    // return to the proxy without the slow-proxy speed floor so the download still finishes.
                    try {
                        downloadToPartial(release, directUrl, partial, abortIfSlowProxy = false, directProbe = true)
                    } catch (directError: CancellationException) {
                        throw directError
                    } catch (_: Exception) {
                        ensureActive()
                        downloadToPartial(release, release.apkUrl, partial, abortIfSlowProxy = false, directProbe = false)
                    }
                } catch (_: Exception) {
                    ensureActive()
                    partial.delete()
                    reportProgress(release, 0L, release.apkSize)
                    downloadToPartial(release, directUrl, partial, abortIfSlowProxy = false, directProbe = false)
                }
            }

            val downloaded = partial.length()
            if (release.apkSize > 0 && downloaded != release.apkSize) {
                throw IOException("文件不完整（$downloaded / ${release.apkSize} 字节）")
            }
            if (release.apkSha256 != null) {
                val actualSha256 = sha256Hex(partial)
                if (release.apkSha256 != actualSha256) {
                    throw IOException("文件校验失败")
                }
            }
            val packageName = appContext.packageManager.getPackageArchiveInfo(partial.path, 0)?.packageName
            if (packageName != appContext.packageName) {
                throw IOException("安装包无效")
            }
            ensureActive()
            if (!partial.renameTo(target)) throw IOException("无法保存安装包")
            target
        } catch (failure: Throwable) {
            partial.delete()
            throw failure
        }
    }

    private suspend fun downloadToPartial(
        release: ReleaseInfo,
        apkUrl: String,
        partial: File,
        abortIfSlowProxy: Boolean,
        directProbe: Boolean,
    ) {
        var retriedAfterRangeError = false
        while (true) {
            val saved = if (partial.isFile) partial.length() else 0L
            val retryFromStart = downloadOnce(
                release = release,
                apkUrl = apkUrl,
                partial = partial,
                saved = saved,
                abortIfSlowProxy = abortIfSlowProxy,
                directProbe = directProbe,
            )
            if (!retryFromStart) return
            if (retriedAfterRangeError) throw IOException("HTTP 416")
            retriedAfterRangeError = true
            partial.delete()
            reportProgress(release, 0L, release.apkSize)
        }
    }

    private suspend fun downloadOnce(
        release: ReleaseInfo,
        apkUrl: String,
        partial: File,
        saved: Long,
        abortIfSlowProxy: Boolean,
        directProbe: Boolean,
    ): Boolean = coroutineScope {
        val activeClient = if (directProbe) directProbeClient else client
        val request = Request.Builder()
            .url(apkUrl)
            .apply {
                if (saved > 0) header("Range", "bytes=$saved-")
            }
            .build()
        val call = activeClient.newCall(request)
        downloadCall = call
        val bytesThisAttempt = AtomicLong(0L)
        val abortedForSlowProxy = AtomicBoolean(false)
        val slowAbortSpeed = AtomicLong(0L)
        val cancelHandle = coroutineContext.job.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        val slowWatchdog = if (abortIfSlowProxy) {
            launch {
                val samples = ArrayDeque<Long>()
                var seconds = 0
                while (true) {
                    delay(1_000L)
                    seconds++
                    samples.addLast(bytesThisAttempt.get())
                    if (samples.size > SpeedWindowSeconds + 1) samples.removeFirst()
                    if (samples.size <= SpeedWindowSeconds) continue
                    val speed = (samples.last() - samples.first()) / SpeedWindowSeconds
                    if (shouldAbortSlowProxy(seconds, speed)) {
                        slowAbortSpeed.set(speed)
                        abortedForSlowProxy.set(true)
                        call.cancel()
                        break
                    }
                }
            }
        } else {
            null
        }

        try {
            call.execute().use { response ->
                if (response.code == 416 && saved > 0) return@coroutineScope true
                val append = saved > 0 && response.code == 206
                if (response.code != 200 && !append) throw IOException("HTTP ${response.code}")
                val body = response.body ?: throw IOException("响应为空")
                val startOffset = if (append) saved else 0L
                val bodyLength = body.contentLength()
                val total = if (bodyLength > 0) startOffset + bodyLength else release.apkSize
                var lastReportedPercent = -1
                body.byteStream().use { input ->
                    FileOutputStream(partial, append).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            ensureActive()
                            if (abortedForSlowProxy.get()) throw ProxySlowException(slowAbortSpeed.get())
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            val received = bytesThisAttempt.addAndGet(read.toLong())
                            val downloaded = startOffset + received
                            val percent = if (total > 0) (downloaded * 100 / total).toInt() else -1
                            if (percent != lastReportedPercent || total <= 0) {
                                lastReportedPercent = percent
                                reportProgress(release, downloaded, total)
                            }
                        }
                    }
                }
                if (bodyLength > 0 && bytesThisAttempt.get() != bodyLength) {
                    if (abortedForSlowProxy.get()) throw ProxySlowException(slowAbortSpeed.get())
                    throw IOException("文件不完整（${startOffset + bytesThisAttempt.get()} / $total 字节）")
                }
            }
            false
        } catch (failure: IOException) {
            ensureActive()
            if (abortedForSlowProxy.get()) throw ProxySlowException(slowAbortSpeed.get())
            throw failure
        } finally {
            slowWatchdog?.cancel()
            cancelHandle.dispose()
            if (downloadCall === call) downloadCall = null
        }
    }

    private fun reportProgress(release: ReleaseInfo, downloaded: Long, total: Long) {
        // Don't resurrect the progress dialog after cancelDownload() reset the state.
        _state.update { current ->
            if (current is UpdateState.Downloading && current.release == release) {
                UpdateState.Downloading(release, downloaded, total)
            } else {
                current
            }
        }
    }

    private fun sha256Hex(file: File): String {
        val sha256 = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                sha256.update(buffer, 0, read)
            }
        }
        return sha256.digest().joinToString("") { "%02x".format(it) }
    }

    private class ProxySlowException(speed: Long) : IOException("Proxy download too slow ($speed B/s)")

    private fun JSONObject.stringOrEmpty(name: String): String = if (isNull(name)) "" else optString(name)

    internal companion object {
        private const val ProxyOrigin = "https://gh.19890704.xyz"
        private const val ProxyGithubPrefix = "$ProxyOrigin/github/"
        private const val Repository = "https://github.com/tiger-git2022/zzz-achievement"
        private const val ProxyRepository = "${ProxyGithubPrefix}tiger-git2022/zzz-achievement"
        private const val UpdateManifestUrl = "$Repository/releases/latest/download/update.json"
        private const val ProxyUpdateManifestUrl = "$ProxyRepository/releases/latest/download/update.json"
        private const val LatestReleaseUrl = "https://api.github.com/repos/tiger-git2022/zzz-achievement/releases/latest"
        private const val ProxyLatestReleaseUrl = "$ProxyOrigin/api/repos/tiger-git2022/zzz-achievement/releases/latest"
        private const val AutoCheckIntervalMillis = 24 * 60 * 60 * 1000L
        private const val KeyLastCheck = "last_check_epoch_millis"
        private const val KeyIgnoredTag = "ignored_tag"
        private const val ProxyMinSpeedBytesPerSec = 200L * 1024
        private const val ProxySlowWarmupSeconds = 8
        private const val SpeedWindowSeconds = 5
        private const val DirectProbeTimeoutSeconds = 10L

        internal fun toDirectGithubUrl(url: String): String? =
            if (url.startsWith(ProxyGithubPrefix)) {
                "https://github.com/" + url.removePrefix(ProxyGithubPrefix)
            } else {
                null
            }

        internal fun shouldAbortSlowProxy(seconds: Int, speedBytesPerSec: Long): Boolean =
            seconds >= ProxySlowWarmupSeconds && speedBytesPerSec < ProxyMinSpeedBytesPerSec

        /** update.json: {"tag_name", "body", "apk": {"name", "size", "sha256"}}, written by the release workflow. */
        fun parseUpdateManifest(body: String, repository: String = Repository): ReleaseInfo {
            val json = JSONObject(body)
            val tagName = checkVersion(json.getString("tag_name"))
            val apk = json.getJSONObject("apk")
            val name = apk.getString("name")
            return ReleaseInfo(
                tagName = tagName,
                notes = json.optString("body").trim(),
                apkUrl = "$repository/releases/download/$tagName/$name",
                apkSize = apk.optLong("size", -1L),
                apkSha256 = apk.optString("sha256").takeIf { it.length == 64 }?.lowercase(),
            )
        }

        fun checkVersion(tagName: String): String =
            tagName.takeIf { AppVersion.parse(it) != null } ?: throw IOException("无法识别版本号 $tagName")
    }
}
