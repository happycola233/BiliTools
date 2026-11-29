package com.happycola233.bilitools.update

import android.app.Service
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.SystemClock
import com.happycola233.bilitools.BiliToolsApp
import com.happycola233.bilitools.R
import com.happycola233.bilitools.core.AppLanguage
import com.happycola233.bilitools.core.StringProvider
import com.happycola233.bilitools.core.AppLog as Log
import com.happycola233.bilitools.core.NetworkDiagnosticInterceptor
import com.happycola233.bilitools.core.appContainer
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.drop
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class UpdateDownloadService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .addInterceptor(
                NetworkDiagnosticInterceptor(
                    tag = TAG,
                ),
            )
            .build()
    }
    private lateinit var notificationManager: UpdateNotificationManager
    private lateinit var packageCleanupManager: UpdatePackageCleanupManager

    private var downloadJob: Job? = null
    private var activeCall: Call? = null
    private val notificationLock = Any()
    private var activeProgress: UpdateProgress? = null
    private val strings by lazy { StringProvider(this) }

    override fun onCreate() {
        super.onCreate()
        notificationManager = UpdateNotificationManager(this)
        packageCleanupManager = UpdatePackageCleanupManager(this)
        notificationManager.ensureChannels()
        serviceScope.launch(Dispatchers.Main.immediate) {
            AppLanguage.changes.drop(1).collect { refreshNotificationLanguage() }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshNotificationLanguage()
    }

    private fun refreshNotificationLanguage() = synchronized(notificationLock) {
        notificationManager.ensureChannels()
        activeProgress?.let { progress ->
            notificationManager.notifyProgress(notificationManager.buildProgressNotification(
                versionLabel = progress.versionLabel,
                downloadedBytes = progress.downloadedBytes,
                totalBytes = progress.totalBytes,
            ))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) return START_NOT_STICKY
        val request = intent.toDownloadRequest() ?: run {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (downloadJob?.isActive == true) {
            return START_NOT_STICKY
        }

        isDownloading = true
        synchronized(notificationLock) {
            activeProgress = UpdateProgress(request.displayVersion, 0L, request.assetSizeBytes)
            startForeground(
                UpdateNotificationManager.NOTIFICATION_ID_PROGRESS,
                notificationManager.buildProgressNotification(
                    versionLabel = request.displayVersion,
                    downloadedBytes = 0L,
                    totalBytes = request.assetSizeBytes,
                ),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        }

        downloadJob = serviceScope.launch {
            try {
                val targetFile = prepareTargetFile(
                    versionName = request.versionName,
                    assetFileName = request.assetFileName,
                )
                downloadApk(request, targetFile)
                finishProgress()
                notificationManager.showReadyToInstall(
                    versionLabel = request.displayVersion,
                    apkPath = targetFile.absolutePath,
                )
                if ((application as? BiliToolsApp)?.isAppInForeground == true) {
                    UpdateInstallActivity.launch(
                        context = this@UpdateDownloadService,
                        apkPath = targetFile.absolutePath,
                    )
                }
            } catch (error: Throwable) {
                runCatching {
                    packageCleanupManager.deleteDownloadedPackages()
                }
                finishProgress()
                notificationManager.showFailure(
                    versionLabel = request.displayVersion,
                    errorMessage = error.message ?: strings.get(R.string.common_error_unknown),
                    releasePageUrl = request.releasePageUrl,
                )
            } finally {
                activeCall = null
                isDownloading = false
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        synchronized(notificationLock) { activeProgress = null }
        activeCall?.cancel()
        downloadJob?.cancel()
        serviceScope.cancel()
        isDownloading = false
        super.onDestroy()
    }

    private fun prepareTargetFile(
        versionName: String,
        assetFileName: String,
    ): File {
        val directory = updatePackageDirectory(this).apply { mkdirs() }
        val targetFileName = updatePackageFileName(
            versionName = versionName,
            assetName = assetFileName,
        )
        directory.listFiles()
            ?.filter { it.isFile && it.name != targetFileName }
            ?.forEach { staleFile ->
                runCatching { staleFile.delete() }
            }
        return File(directory, targetFileName).apply {
            parentFile?.mkdirs()
            if (exists()) {
                delete()
            }
        }
    }

    private suspend fun downloadApk(
        request: UpdateDownloadRequest,
        targetFile: File,
    ) {
        val gitHubRouteManager = applicationContext.appContainer.gitHubRouteManager
        val routes = gitHubRouteManager.releaseAssetCandidates(request.downloadUrl)
        var lastError: Throwable? = null

        for (route in routes) {
            try {
                serviceScope.coroutineContext.ensureActive()
                if (targetFile.exists()) {
                    targetFile.delete()
                }
                publishProgress(
                    versionLabel = request.displayVersion,
                    downloadedBytes = 0L,
                    totalBytes = request.assetSizeBytes,
                )
                downloadApkViaRoute(request, targetFile, route)
                gitHubRouteManager.markSuccess(GitHubRoutePurpose.ReleaseAsset, route.routeId)
                Log.i(TAG, "[update] selected asset route=${route.routeId}")
                return
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                lastError = error
                gitHubRouteManager.markFailure(GitHubRoutePurpose.ReleaseAsset, route.routeId)
                runCatching {
                    if (targetFile.exists()) {
                        targetFile.delete()
                    }
                }
                Log.w(
                    TAG,
                    "[update] asset route failed, route=${route.routeId}, error=${error.message}",
                )
            }
        }

        throw IOException(strings.get(R.string.update_error_no_route), lastError)
    }

    private fun downloadApkViaRoute(
        request: UpdateDownloadRequest,
        targetFile: File,
        route: GitHubResolvedRoute,
    ) {
        val httpRequest = Request.Builder()
            .url(route.url)
            .header("Accept", "application/octet-stream")
            .header("User-Agent", "BiliTools-Android")
            .get()
            .build()

        try {
            activeCall = httpClient.newCall(httpRequest)
            activeCall!!.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code}")
                }
                val body = response.body
                val totalBytes = body.contentLength().takeIf { it > 0L } ?: request.assetSizeBytes

                val sha256 = MessageDigest.getInstance("SHA-256")
                body.byteStream().buffered().use { input ->
                    targetFile.outputStream().buffered().use { output ->
                        val headerBuffer = ByteArray(APK_SIGNATURE_PROBE_BYTES)
                        val headerRead = input.read(headerBuffer)
                        if (!looksLikeApkContent(headerBuffer, headerRead, response.header("Content-Type"))) {
                            throw IOException("Invalid APK response")
                        }
                        if (headerRead > 0) {
                            output.write(headerBuffer, 0, headerRead)
                            sha256.update(headerBuffer, 0, headerRead)
                        }

                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var downloadedBytes = headerRead.coerceAtLeast(0).toLong()
                        var lastPublishMs = 0L

                        while (true) {
                            serviceScope.coroutineContext.ensureActive()
                            val readCount = input.read(buffer)
                            if (readCount < 0) break
                            output.write(buffer, 0, readCount)
                            sha256.update(buffer, 0, readCount)
                            downloadedBytes += readCount

                            val now = SystemClock.elapsedRealtime()
                            if (now - lastPublishMs >= PROGRESS_UPDATE_INTERVAL_MS) {
                                publishProgress(
                                    versionLabel = request.displayVersion,
                                    downloadedBytes = downloadedBytes,
                                    totalBytes = totalBytes,
                                )
                                lastPublishMs = now
                            }
                        }
                        output.flush()
                        publishProgress(
                            versionLabel = request.displayVersion,
                            downloadedBytes = downloadedBytes,
                            totalBytes = totalBytes,
                        )
                        verifyDownloadedPackage(
                            request = request,
                            downloadedBytes = downloadedBytes,
                            actualSha256 = sha256.digest().toHexString(),
                        )
                    }
                }
            }
        } finally {
            activeCall = null
        }
    }

    /**
     * 按 GitHub 记录的大小与 SHA-256 核对下载结果。镜像缓存了旧文件或自有存储尚未同步时，
     * 抛出异常让调用方换下一条线路，避免把不完整或不对应的安装包交给系统安装器。
     */
    private fun verifyDownloadedPackage(
        request: UpdateDownloadRequest,
        downloadedBytes: Long,
        actualSha256: String,
    ) {
        if (request.assetSizeBytes > 0L && downloadedBytes != request.assetSizeBytes) {
            throw IOException(
                "APK size mismatch, expected=${request.assetSizeBytes}, actual=$downloadedBytes",
            )
        }
        val expectedSha256 = request.sha256 ?: return
        if (actualSha256 != expectedSha256) {
            throw IOException("APK SHA-256 mismatch, expected=$expectedSha256, actual=$actualSha256")
        }
    }

    private fun looksLikeApkContent(
        header: ByteArray,
        headerRead: Int,
        contentType: String?,
    ): Boolean {
        if (headerRead < 2) return false
        if (contentType?.contains("text/html", ignoreCase = true) == true) return false
        if (contentType?.contains("text/plain", ignoreCase = true) == true) return false
        return header[0] == ZIP_MAGIC_P.toByte() && header[1] == ZIP_MAGIC_K.toByte()
    }

    private fun publishProgress(
        versionLabel: String,
        downloadedBytes: Long,
        totalBytes: Long,
    ) = synchronized(notificationLock) {
        if (activeProgress == null) return@synchronized
        activeProgress = UpdateProgress(versionLabel, downloadedBytes, totalBytes)
        notificationManager.notifyProgress(
            notificationManager.buildProgressNotification(
                versionLabel = versionLabel,
                downloadedBytes = downloadedBytes,
                totalBytes = totalBytes,
            ),
        )
    }

    private fun finishProgress() = synchronized(notificationLock) {
        activeProgress = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private data class UpdateProgress(
        val versionLabel: String,
        val downloadedBytes: Long,
        val totalBytes: Long,
    )

    private fun Intent.toDownloadRequest(): UpdateDownloadRequest? {
        val versionName = getStringExtra(EXTRA_VERSION_NAME)?.trim().orEmpty()
        val tagName = getStringExtra(EXTRA_TAG_NAME)?.trim().orEmpty()
        val releaseTitle = getStringExtra(EXTRA_RELEASE_TITLE)?.trim().orEmpty()
        val releasePageUrl = getStringExtra(EXTRA_RELEASE_URL)?.trim().orEmpty()
        val downloadUrl = getStringExtra(EXTRA_APK_DOWNLOAD_URL)?.trim().orEmpty()
        val assetFileName = getStringExtra(EXTRA_APK_FILE_NAME)?.trim().orEmpty()
        if (versionName.isBlank() || releasePageUrl.isBlank() || downloadUrl.isBlank()) {
            return null
        }
        return UpdateDownloadRequest(
            versionName = versionName,
            tagName = tagName,
            releaseTitle = releaseTitle,
            releasePageUrl = releasePageUrl,
            downloadUrl = downloadUrl,
            assetFileName = assetFileName,
            assetSizeBytes = getLongExtra(EXTRA_APK_SIZE_BYTES, -1L),
            sha256 = getStringExtra(EXTRA_APK_SHA256),
        )
    }

    private data class UpdateDownloadRequest(
        val versionName: String,
        val tagName: String,
        val releaseTitle: String,
        val releasePageUrl: String,
        val downloadUrl: String,
        val assetFileName: String,
        val assetSizeBytes: Long,
        val sha256: String?,
    ) {
        val displayVersion: String
            get() = tagName.ifBlank {
                releaseTitle.ifBlank {
                    "v$versionName"
                }
            }
    }

    companion object {
        private const val TAG = "UpdateDownloadSvc"
        const val ACTION_START = "com.happycola233.bilitools.update.action.START"

        const val EXTRA_VERSION_NAME = "extra_version_name"
        const val EXTRA_TAG_NAME = "extra_tag_name"
        const val EXTRA_RELEASE_TITLE = "extra_release_title"
        const val EXTRA_RELEASE_URL = "extra_release_url"
        const val EXTRA_APK_DOWNLOAD_URL = "extra_apk_download_url"
        const val EXTRA_APK_FILE_NAME = "extra_apk_file_name"
        const val EXTRA_APK_SIZE_BYTES = "extra_apk_size_bytes"
        const val EXTRA_APK_SHA256 = "extra_apk_sha256"

        @Volatile
        var isDownloading: Boolean = false
            private set

        private const val APK_SIGNATURE_PROBE_BYTES = 4
        private const val PROGRESS_UPDATE_INTERVAL_MS = 400L
        private const val ZIP_MAGIC_P = 0x50
        private const val ZIP_MAGIC_K = 0x4B
    }
}
