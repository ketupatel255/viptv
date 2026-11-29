package com.viptv.app.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

class OTAUpdateManager(private val context: Context) {

    companion object {
        private const val TAG = "OTAUpdateManager"
        const val VERSION_URL = "https://raw.githubusercontent.com/ketupatel255/viptv/main/version.json"
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val releaseNotes: String,
        val mandatory: Boolean,
        val currentVersionName: String,
        val currentVersionCode: Long
    )

    fun getCurrentAppVersion(): Pair<String, Long> {
        return try {
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val vName = packageInfo.versionName ?: "1.0.0"
            val vCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                packageInfo.versionCode.toLong()
            }
            Pair(vName, vCode)
        } catch (e: Exception) {
            Log.e(TAG, "Error reading package info", e)
            Pair("1.0.0", 1L)
        }
    }

    suspend fun checkForUpdate(): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            // Append timestamp to prevent aggressive caching
            val urlWithTimestamp = "$VERSION_URL?t=${System.currentTimeMillis()}"
            val request = Request.Builder()
                .url(urlWithTimestamp)
                .header("Cache-Control", "no-cache")
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Log.w(TAG, "Failed to fetch version.json, response code: ${response.code}")
                return@withContext null
            }

            val jsonString = response.body?.string() ?: return@withContext null
            val json = JSONObject(jsonString)

            val remoteVersionCode = json.optInt("versionCode", 1)
            val remoteVersionName = json.optString("versionName", "1.0.0")
            val apkUrl = json.optString("apkUrl", "")
            val releaseNotes = json.optString("releaseNotes", "New update available with performance enhancements and bug fixes.")
            val mandatory = json.optBoolean("mandatory", false)

            val (currentVName, currentVCode) = getCurrentAppVersion()

            Log.d(TAG, "Version Check: Local=[$currentVName ($currentVCode)], Remote=[$remoteVersionName ($remoteVersionCode)]")

            if (remoteVersionCode > currentVCode && apkUrl.isNotEmpty()) {
                return@withContext UpdateInfo(
                    versionCode = remoteVersionCode,
                    versionName = remoteVersionName,
                    apkUrl = apkUrl,
                    releaseNotes = releaseNotes,
                    mandatory = mandatory,
                    currentVersionName = currentVName,
                    currentVersionCode = currentVCode
                )
            } else {
                return@withContext null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking for update", e)
            return@withContext null
        }
    }

    suspend fun downloadUpdate(
        apkUrl: String,
        onProgress: (percent: Int, downloadedMB: Float, totalMB: Float) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(apkUrl)
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Log.e(TAG, "Download failed: HTTP ${response.code}")
                return@withContext null
            }

            val body = response.body ?: return@withContext null
            val contentLength = body.contentLength()

            val updateFile = File(context.cacheDir, "VIPTV-update.apk")
            if (updateFile.exists()) {
                updateFile.delete()
            }

            var inputStream: InputStream? = null
            var outputStream: FileOutputStream? = null

            try {
                inputStream = body.byteStream()
                outputStream = FileOutputStream(updateFile)

                val buffer = ByteArray(8192)
                var bytesRead: Int
                var totalBytesRead = 0L

                while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                    outputStream.write(buffer, 0, bytesRead)
                    totalBytesRead += bytesRead

                    if (contentLength > 0) {
                        val percent = ((totalBytesRead * 100) / contentLength).toInt()
                        val downloadedMB = totalBytesRead / (1024f * 1024f)
                        val totalMB = contentLength / (1024f * 1024f)
                        withContext(Dispatchers.Main) {
                            onProgress(percent, downloadedMB, totalMB)
                        }
                    }
                }
                outputStream.flush()
                Log.d(TAG, "APK download complete: ${updateFile.length()} bytes")
                return@withContext updateFile
            } finally {
                inputStream?.close()
                outputStream?.close()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error downloading update APK", e)
            return@withContext null
        }
    }

    fun installApk(apkFile: File) {
        try {
            if (!apkFile.exists() || apkFile.length() < 1024 * 1024) {
                Log.e(TAG, "Invalid APK file to install: ${apkFile.absolutePath}")
                return
            }

            val apkUri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.provider",
                apkFile
            )

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
            }

            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Error triggering APK installation", e)
        }
    }
}
