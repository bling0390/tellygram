package tv.telegram.ui.settings

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import org.json.JSONException
import org.json.JSONObject
import tv.telegram.BuildConfig
import tv.telegram.R

internal const val PERSONAL_UPDATE_WORK = "tellygram-personal-update"

internal const val KEY_UPDATE_STAGE = "stage"
internal const val KEY_UPDATE_APK = "apk"
internal const val KEY_UPDATE_VERSION = "version"
internal const val KEY_UPDATE_SIZE = "size"
internal const val KEY_UPDATE_ERROR = "error"
internal const val KEY_UPDATE_TARGET = "target"
private const val UPDATE_API_BASE = "https://tellygram.app"
private const val UPDATE_POLL_MS = 5_000L
private const val UPDATE_DEADLINE_MS = 8 * 60_000L

internal enum class UpdateStage { Requesting, Building, Downloading, Verifying }

internal sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data class Running(val stage: UpdateStage) : UpdateUiState
    data class Ready(val version: String, val apkPath: String, val sizeBytes: Long) : UpdateUiState
    data class Failed(val message: String, val targetVersion: String = "") : UpdateUiState
}

internal object PersonalUpdate {

    private const val PREFS = "tellygram_update"
    private const val KEY_WORK_ID = "work_id"

    fun start(context: Context, targetVersion: String): UUID {
        val request = OneTimeWorkRequestBuilder<PersonalUpdateWorker>()
            .setInputData(workDataOf(KEY_UPDATE_TARGET to targetVersion))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            PERSONAL_UPDATE_WORK,
            ExistingWorkPolicy.REPLACE,
            request,
        )
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_WORK_ID, request.id.toString())
            .apply()
        Log.i("PersonalUpdate", "personal update requested (target=$targetVersion, work=${request.id})")
        return request.id
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(PERSONAL_UPDATE_WORK)
    }

    fun knownWorkId(context: Context): UUID? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_WORK_ID, null)
            ?: return null
        return runCatching { UUID.fromString(raw) }.getOrNull()
    }

    fun forgetWork(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_WORK_ID)
            .apply()
    }

    /** Launches the system package installer, or its "install unknown apps" permission screen. */
    fun install(context: Context, apkPath: String): Boolean {
        val file = File(apkPath)
        if (!file.isFile) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val settings = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching { context.startActivity(settings) }.isSuccess
        }
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull() ?: return false
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return runCatching { context.startActivity(intent) }.isSuccess
    }
}

internal fun updateUiState(workInfo: WorkInfo, context: Context): UpdateUiState =
    when (workInfo.state) {
        WorkInfo.State.ENQUEUED -> UpdateUiState.Running(UpdateStage.Requesting)
        WorkInfo.State.RUNNING -> UpdateUiState.Running(stageOf(workInfo))
        WorkInfo.State.SUCCEEDED -> UpdateUiState.Ready(
            version = workInfo.outputData.getString(KEY_UPDATE_VERSION).orEmpty(),
            apkPath = workInfo.outputData.getString(KEY_UPDATE_APK).orEmpty(),
            sizeBytes = workInfo.outputData.getLong(KEY_UPDATE_SIZE, 0L),
        )
        WorkInfo.State.FAILED -> UpdateUiState.Failed(
            workInfo.outputData.getString(KEY_UPDATE_ERROR)
                ?: context.getString(R.string.settings_update_failed_build),
            workInfo.outputData.getString(KEY_UPDATE_TARGET).orEmpty(),
        )
        WorkInfo.State.CANCELLED,
        WorkInfo.State.BLOCKED,
        -> UpdateUiState.Idle
    }

private fun stageOf(workInfo: WorkInfo): UpdateStage =
    when (workInfo.progress.getString(KEY_UPDATE_STAGE)) {
        "building" -> UpdateStage.Building
        "downloading" -> UpdateStage.Downloading
        "verifying" -> UpdateStage.Verifying
        else -> UpdateStage.Requesting
    }

private class CiHttpException(val status: Int, message: String) : IOException(message)
private class UpdateFailureException(message: String) : Exception(message)

internal class PersonalUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        val targetVersion = inputData.getString(KEY_UPDATE_TARGET).orEmpty()
        val apiId = BuildConfig.TG_API_ID
        val apiHash = BuildConfig.TG_API_HASH
        if (apiId == 0 || apiHash.isBlank()) {
            return fail(context.getString(R.string.settings_update_failed_no_credentials))
        }

        return try {
            setProgress(workDataOf(KEY_UPDATE_STAGE to "requesting"))
            val jobId = requestBuild(apiId, apiHash, preferredAbi())
            Log.i(TAG, "ci job created: $jobId")

            setProgress(workDataOf(KEY_UPDATE_STAGE to "building"))
            val job = awaitJob(jobId) ?: return fail(context.getString(R.string.settings_update_failed_timeout))

            val version = job.optString("version").ifBlank { targetVersion }
            val versionCode = job.optLong("version_code", 0L)
            val sha256 = job.optString("sha256").lowercase()
            val size = job.optLong("size", 0L)
            val download = job.optString("download")
            if (download.isBlank() || sha256.isBlank()) {
                return fail(context.getString(R.string.settings_update_failed_bad_response))
            }

            setProgress(workDataOf(KEY_UPDATE_STAGE to "downloading"))
            val apk = downloadApk(context, download, version)

            setProgress(workDataOf(KEY_UPDATE_STAGE to "verifying"))
            val problem = verifyUpdate(context, apk, version, versionCode, sha256, size)
            if (problem != null) {
                apk.delete()
                return fail(problem)
            }

            Log.i(TAG, "update ready: version=$version path=${apk.absolutePath} size=${apk.length()}")
            Result.success(
                workDataOf(
                    KEY_UPDATE_APK to apk.absolutePath,
                    KEY_UPDATE_VERSION to version,
                    KEY_UPDATE_SIZE to apk.length(),
                ),
            )
        } catch (e: CiHttpException) {
            fail(messageFor(context, e.status))
        } catch (e: UpdateFailureException) {
            fail(e.message ?: context.getString(R.string.settings_update_failed_build))
        } catch (e: IOException) {
            Log.w(TAG, "update network failure", e)
            fail(context.getString(R.string.settings_update_failed_network))
        } catch (e: JSONException) {
            Log.w(TAG, "unexpected update response", e)
            fail(context.getString(R.string.settings_update_failed_bad_response))
        }
    }

    private suspend fun awaitJob(jobId: String): JSONObject? {
        val deadline = SystemClock.elapsedRealtime() + UPDATE_DEADLINE_MS
        while (!isStopped) {
            val job = getJob(jobId)
            when (job.optString("state")) {
                "queued", "building", "uploading" -> Unit
                "done" -> return job
                "failed" -> throw UpdateFailureException(
                    job.optString("error").ifBlank {
                        applicationContext.getString(R.string.settings_update_failed_build)
                    },
                )
                else -> throw JSONException("unknown job state ${job.optString("state")}")
            }
            if (SystemClock.elapsedRealtime() >= deadline) return null
            delay(UPDATE_POLL_MS)
        }
        return null
    }

    private fun fail(message: String): Result {
        Log.w(TAG, "update failed: $message")
        return Result.failure(
            workDataOf(
                KEY_UPDATE_ERROR to message,
                KEY_UPDATE_TARGET to inputData.getString(KEY_UPDATE_TARGET).orEmpty(),
            ),
        )
    }

    private fun messageFor(context: Context, status: Int): String = when (status) {
        429 -> context.getString(R.string.settings_update_failed_rate_limited)
        403, 404, 410 -> context.getString(R.string.settings_update_failed_job_expired)
        502, 503 -> context.getString(R.string.settings_update_failed_service)
        else -> context.getString(R.string.settings_update_failed_build)
    }

    private fun preferredAbi(): String =
        Build.SUPPORTED_ABIS.firstOrNull {
            it == "arm64-v8a" || it == "armeabi-v7a" || it == "x86_64"
        } ?: "universal"

    companion object {
        private const val TAG = "PersonalUpdate"
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 30_000
    }

    private fun requestBuild(apiId: Int, apiHash: String, abi: String): String {
        val payload = JSONObject()
            .put("api_id", apiId.toString())
            .put("api_hash", apiHash)
            .put("abi", abi)
            .toString()
        val conn = openConnection("$UPDATE_API_BASE/ci/request", "POST")
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("Accept", "application/json")
        try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val body = readBody(conn)
            if (code != 202) throw CiHttpException(code, body.take(500))
            return JSONObject(body).optString("jobId").ifBlank { throw JSONException("no jobId") }
        } finally {
            conn.disconnect()
        }
    }

    private fun getJob(jobId: String): JSONObject {
        val encoded = URLEncoder.encode(jobId, "UTF-8")
        val conn = openConnection("$UPDATE_API_BASE/ci/job/$encoded", "GET")
        try {
            val code = conn.responseCode
            val body = readBody(conn)
            if (code != 200) throw CiHttpException(code, body.take(500))
            return JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(url: String, method: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "tellygram/${BuildConfig.VERSION_NAME}")
        }

    private fun readBody(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
    }

    private fun downloadApk(context: Context, url: String, version: String): File {
        val dir = File(context.filesDir, "updates").apply { mkdirs() }
        val out = File(dir, "tellygram-$version.apk")
        val part = File(dir, "tellygram-$version.apk.part")
        out.delete()
        part.delete()
        val conn = openConnection(url, "GET")
        connectAndDownload(
            conn,
            part,
            context.getString(R.string.settings_update_failed_download),
        )
        if (!part.renameTo(out)) {
            part.delete()
            throw UpdateFailureException(context.getString(R.string.settings_update_failed_download))
        }
        return out
    }

    private fun connectAndDownload(conn: HttpURLConnection, out: File, errorMessage: String) {
        try {
            val code = conn.responseCode
            if (code != 200) throw CiHttpException(code, "download failed: $code")
            conn.inputStream.use { input ->
                FileOutputStream(out).use { output -> input.copyTo(output, 64 * 1024) }
            }
        } catch (e: CiHttpException) {
            out.delete()
            throw e
        } catch (e: IOException) {
            out.delete()
            Log.w(TAG, "download failed", e)
            throw UpdateFailureException(errorMessage)
        } finally {
            conn.disconnect()
        }
    }

    private fun verifyUpdate(
        context: Context,
        apk: File,
        version: String,
        versionCode: Long,
        sha256: String,
        size: Long,
    ): String? {
        val verifyError = context.getString(R.string.settings_update_failed_verify)
        if (size > 0 && apk.length() != size) {
            Log.w(TAG, "verify: size ${apk.length()} != $size")
            return verifyError
        }
        if (sha256File(apk) != sha256.lowercase()) {
            Log.w(TAG, "verify: sha256 mismatch")
            return verifyError
        }

        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: run {
            Log.w(TAG, "verify: cannot parse downloaded APK")
            return verifyError
        }
        if (archive.packageName != context.packageName) {
            Log.w(TAG, "verify: package ${archive.packageName} != ${context.packageName}")
            return verifyError
        }
        val archiveCode = PackageInfoCompat.getLongVersionCode(archive)
        val current = pm.getPackageInfo(context.packageName, flags)
        val currentCode = PackageInfoCompat.getLongVersionCode(current)
        if (archiveCode <= currentCode) {
            Log.w(TAG, "verify: versionCode $archiveCode <= installed $currentCode")
            return verifyError
        }
        if (versionCode > 0 && archiveCode != versionCode) {
            Log.w(TAG, "verify: versionCode $archiveCode != job $versionCode")
            return verifyError
        }
        if (!archive.versionName.isNullOrEmpty() && archive.versionName != version) {
            Log.w(TAG, "verify: versionName ${archive.versionName} != job $version")
            return verifyError
        }

        val oldSigners = signerDigests(current)
        val newSigners = signerDigests(archive)
        if (oldSigners.isEmpty() || newSigners.isEmpty() || oldSigners != newSigners) {
            Log.w(TAG, "verify: signer mismatch installed=$oldSigners downloaded=$newSigners")
            return verifyError
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun signerDigests(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            info.signatures
        }
        return signatures?.map { sha256Bytes(it.toByteArray()) }?.toSet().orEmpty()
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun sha256Bytes(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
