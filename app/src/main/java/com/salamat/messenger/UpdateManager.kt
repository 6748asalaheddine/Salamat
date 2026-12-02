package com.salamat.messenger

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Forced in-app updater backed by GitHub Releases — crash-proof.
 *
 * On launch we query the latest release of [RELEASES_LATEST_URL]. If the remote
 * `tag_name` is numerically newer than the installed `versionName`, we show a
 * non-cancelable dialog, download the APK asset, and open the system installer.
 *
 * Hard guarantees:
 *  - the ENTIRE update check is wrapped in try/catch (network, timeout, JSON,
 *    dialog, FileProvider, permission, install errors all swallowed + logged);
 *  - network + JSON run OFF the main thread (OkHttp async); UI hops run on main;
 *  - if the check takes > [UPDATE_CHECK_TIMEOUT_MS] ms, the user proceeds;
 *  - if ANYTHING fails before an update is confirmed, the user proceeds;
 *  - missing `REQUEST_INSTALL_PACKAGES` / unknown-sources does NOT crash;
 *  - no-op if the activity is finishing/destroyed.
 */
object UpdateManager {

    const val RELEASES_LATEST_URL =
        "https://api.github.com/repos/6748asalaheddine/Salamat/releases/latest"

    /** If the update check isn't finished in time, proceed to the app anyway. */
    const val UPDATE_CHECK_TIMEOUT_MS = 3_000L

    private const val APP_NAME = "Salamat"
    private const val USER_AGENT = "Salamat-Android"
    private const val TAG = "SalamatUpdate"
    private const val APK_FILE_NAME = "salamat-update.apk"
    private const val FILE_PROVIDER_SUFFIX = ".fileprovider"

    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(UPDATE_CHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(UPDATE_CHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(UPDATE_CHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    /**
     * Check for an update. [onProceed] runs on the main thread when it's safe to
     * continue. It is NOT called when a forced update has been triggered.
     * The entire body is guarded; nothing here may crash the caller.
     */
    fun check(activity: Activity, onProceed: () -> Unit) {
        try {
            if (!canShow(activity)) return

            val checking = try { showCheckingDialog(activity) } catch (t: Throwable) {
                log("checking dialog failed", t); null
            }

            val checkFinished = AtomicBoolean(false)
            val callRef = AtomicReference<Call?>(null)

            // 3-second safety: proceed even if GitHub never answers.
            val timeout = Runnable {
                try {
                    if (checkFinished.compareAndSet(false, true)) {
                        try { callRef.get()?.cancel() } catch (_: Throwable) { /* ignore */ }
                        safeDismiss(checking)
                        proceedSafely(activity, onProceed)
                    }
                } catch (t: Throwable) { log("timeout handler failed", t) }
            }

            try {
                main.postDelayed(timeout, UPDATE_CHECK_TIMEOUT_MS)
            } catch (t: Throwable) { log("postDelayed failed", t) }

            fun proceedOnce() {
                try {
                    if (!checkFinished.compareAndSet(false, true)) return
                    try { main.removeCallbacks(timeout) } catch (_: Throwable) { /* ignore */ }
                    safeDismiss(checking)
                    proceedSafely(activity, onProceed)
                } catch (t: Throwable) { log("proceed failed", t) }
            }

            fun startForced(apkUrl: String) {
                try {
                    if (!checkFinished.compareAndSet(false, true)) return
                    try { main.removeCallbacks(timeout) } catch (_: Throwable) { /* ignore */ }
                    safeDismiss(checking)
                    main.post {
                        try {
                            if (canShow(activity)) startForcedUpdate(activity, apkUrl)
                            else proceedSafely(activity, onProceed)
                        } catch (t: Throwable) { log("startForced failed", t); proceedSafely(activity, onProceed) }
                    }
                } catch (t: Throwable) { log("startForced failed", t); proceedSafely(activity, onProceed) }
            }

            val request = Request.Builder()
                .url(RELEASES_LATEST_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", USER_AGENT)
                .get()
                .build()

            try {
                val call = http.newCall(request)
                callRef.set(call)
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        // GitHub unreachable: log + proceed, never crash/block.
                        log("update check failed: ${e.message}", e)
                        proceedOnce()
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use { result ->
                                try {
                                    if (checkFinished.get()) return@use
                                    if (!result.isSuccessful) {
                                        log("update check HTTP ${result.code}")
                                        proceedOnce()
                                        return@use
                                    }
                                    val raw = result.body?.string().orEmpty()
                                    val json = JSONObject(raw)
                                    val remoteTag = json.optString("tag_name").ifBlank { json.optString("name") }
                                    val remoteVersion = normalizeVersion(remoteTag)
                                    val apkUrl = findApkAssetUrl(json.optJSONArray("assets"))
                                    val currentVersion = currentVersionName(activity)

                                    if (remoteVersion.isNotBlank() &&
                                        isRemoteNewer(remoteVersion, currentVersion) &&
                                        !apkUrl.isNullOrBlank()
                                    ) {
                                        startForced(apkUrl!!)
                                    } else {
                                        log("no update. current=$currentVersion remote=$remoteVersion")
                                        proceedOnce()
                                    }
                                } catch (t: Throwable) {
                                    log("update parse failed: ${t.message}", t)
                                    proceedOnce()
                                }
                            }
                        } catch (t: Throwable) {
                            log("onResponse failed: ${t.message}", t)
                            proceedOnce()
                        }
                    }
                })
            } catch (t: Throwable) {
                log("enqueue failed: ${t.message}", t)
                proceedOnce()
            }
        } catch (t: Throwable) {
            // Absolute last resort: never propagate.
            log("check crashed: ${t.message}", t)
            try { proceedSafely(activity, onProceed) } catch (_: Throwable) { /* ignore */ }
        }
    }

    /* ------------------------------------------------------------ */
    /* Dialogs                                                      */
    /* ------------------------------------------------------------ */

    private fun showCheckingDialog(activity: Activity): AlertDialog? {
        return try {
            val progress = ProgressBar(activity).apply { isIndeterminate = true }
            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(APP_NAME)
                .setMessage(activity.getString(R.string.checking_updates))
                .setView(progress)
                .setCancelable(false)
                .create()
            dialog.setCanceledOnTouchOutside(false)
            dialog.show()
            dialog
        } catch (t: Throwable) {
            log("checking dialog failed", t); null
        }
    }

    private fun startForcedUpdate(activity: Activity, apkUrl: String) {
        try {
            val padding = (24 * activity.resources.displayMetrics.density).toInt().coerceAtLeast(24)
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padding, padding, padding, padding)
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 0
                isIndeterminate = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val progressText = TextView(activity).apply {
                text = "0%"
                gravity = Gravity.CENTER
                setPadding(0, padding / 2, 0, 0)
            }
            container.addView(progressBar)
            container.addView(progressText)

            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(APP_NAME)
                .setMessage(activity.getString(R.string.update_available))
                .setView(container)
                .setCancelable(false)          // forced update: no skip/cancel
                .create()
            dialog.setCanceledOnTouchOutside(false)
            dialog.show()

            downloadApk(activity, apkUrl, progressBar, progressText, dialog)
        } catch (t: Throwable) {
            log("forced update dialog failed", t)
            // Even if we can't render the update UI, never crash.
        }
    }

    /* ------------------------------------------------------------ */
    /* Download (background, async, guarded)                        */
    /* ------------------------------------------------------------ */

    private fun downloadApk(
        activity: Activity,
        url: String,
        progressBar: ProgressBar,
        progressText: TextView,
        dialog: AlertDialog
    ) {
        val target = try { File(activity.cacheDir, APK_FILE_NAME) } catch (t: Throwable) {
            log("cacheDir failed", t); return
        }
        try { if (target.exists()) target.delete() } catch (_: Throwable) { /* ignore */ }

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/octet-stream")
            .get()
            .build()

        try {
            http.newBuilder()
                .callTimeout(120, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()
                .newCall(request)
                .enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        log("apk download failed: ${e.message}", e)
                        post { progressText.text = activity.getString(R.string.update_failed) }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use { result ->
                                try {
                                    if (!result.isSuccessful) {
                                        log("apk download HTTP ${result.code}")
                                        post { progressText.text = activity.getString(R.string.update_failed) }
                                        return@use
                                    }
                                    val body = result.body ?: run {
                                        post { progressText.text = activity.getString(R.string.update_failed) }
                                        return@use
                                    }
                                    val total = body.contentLength()
                                    body.byteStream().use { input ->
                                        FileOutputStream(target).use { output ->
                                            val buffer = ByteArray(16 * 1024)
                                            var read: Int
                                            var downloaded = 0L
                                            while (input.read(buffer).also { read = it } != -1) {
                                                output.write(buffer, 0, read)
                                                downloaded += read
                                                val pct = if (total > 0) {
                                                    ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                                                } else 0
                                                post {
                                                    progressBar.progress = pct
                                                    progressText.text = "$pct%"
                                                }
                                            }
                                            output.flush()
                                        }
                                    }
                                    post {
                                        progressBar.progress = 100
                                        progressText.text = "100%"
                                        safeDismiss(dialog)
                                        openInstaller(activity, target)
                                    }
                                } catch (t: Throwable) {
                                    log("apk save failed: ${t.message}", t)
                                    post { progressText.text = activity.getString(R.string.update_failed) }
                                }
                            }
                        } catch (t: Throwable) {
                            log("onResponse(apk) failed: ${t.message}", t)
                            post { progressText.text = activity.getString(R.string.update_failed) }
                        }
                    }
                })
        } catch (t: Throwable) {
            log("apk enqueue failed: ${t.message}", t)
        }
    }

    /* ------------------------------------------------------------ */
    /* Install (never crash on missing permission)                  */
    /* ------------------------------------------------------------ */

    private fun openInstaller(activity: Activity, apkFile: File) {
        try {
            if (!apkFile.exists() || apkFile.length() <= 0L) {
                log("apk file missing/empty"); return
            }

            // VERIFY before installing: the downloaded APK must be our package AND
            // have a numeric versionName strictly greater than the installed one
            // (and a higher versionCode so Android allows the upgrade).
            if (!verifyApkNewer(activity, apkFile)) {
                log("downloaded APK is not newer / wrong package; not installing")
                return
            }

            // REQUEST_INSTALL_PACKAGES is a manifest permission; on Android 8+
            // the user must also allow "install unknown apps" for this app.
            // Never crash if it's not granted yet — open the system screen instead.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val canInstall = try {
                    activity.packageManager.canRequestPackageInstalls()
                } catch (t: Throwable) { log("canRequestPackageInstalls failed", t); true }

                if (!canInstall) {
                    log("install permission not granted; opening unknown-apps settings")
                    try {
                        val settings = Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${activity.packageName}")
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        activity.startActivity(settings)
                    } catch (t: Throwable) { log("cannot open unknown-apps settings", t) }
                    return
                }
            }

            val authority = activity.packageName + FILE_PROVIDER_SUFFIX
            val uri = try {
                FileProvider.getUriForFile(activity, authority, apkFile)
            } catch (t: Throwable) { log("FileProvider failed", t); return }

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            try {
                activity.startActivity(intent)
            } catch (t: ActivityNotFoundException) {
                log("no installer activity", t); return
            } catch (t: SecurityException) {
                log("installer security exception (permission not granted)", t); return
            } catch (t: Throwable) {
                log("startActivity(installer) failed", t); return
            }

            // After installation the app is replaced & restarted; close now.
            try { activity.finishAffinity() } catch (_: Throwable) { /* ignore */ }
        } catch (t: Throwable) {
            log("openInstaller failed: ${t.message}", t)
        }
    }

    /* ------------------------------------------------------------ */
    /* Proceed + helpers (all guarded)                              */
    /* ------------------------------------------------------------ */

    private fun proceedSafely(activity: Activity, onProceed: () -> Unit) {
        try {
            main.post {
                try {
                    if (canShow(activity)) onProceed()
                } catch (t: Throwable) { log("onProceed failed", t) }
            }
        } catch (t: Throwable) { log("post(onProceed) failed", t) }
    }

    private fun post(block: () -> Unit) {
        try { main.post { try { block() } catch (t: Throwable) { log("ui post failed", t) } } }
        catch (t: Throwable) { log("post failed", t) }
    }

    private fun safeDismiss(dialog: AlertDialog?) {
        try { if (dialog?.isShowing == true) dialog.dismiss() } catch (_: Throwable) { /* ignore */ }
    }

    private fun canShow(activity: Activity): Boolean =
        !activity.isFinishing && !activity.isDestroyed

    /** Verify downloaded APK package + versionName > current, versionCode > current. Never throws. */
    private fun verifyApkNewer(activity: Activity, apkFile: File): Boolean {
        return try {
            val pm = activity.packageManager
            @Suppress("DEPRECATION")
            val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, 0) ?: run {
                log("getPackageArchiveInfo returned null"); return false
            }
            // must be the same app
            if (archive.packageName != activity.packageName) {
                log("wrong package in APK: ${archive.packageName} != ${activity.packageName}"); return false
            }
            val apkVersionName = archive.versionName.orEmpty()
            val currentVersionName = currentVersionName(activity)
            // requirement: numeric versionName strictly greater
            if (!isRemoteNewer(apkVersionName, currentVersionName)) {
                log("apk versionName '$apkVersionName' not > current '$currentVersionName'"); return false
            }
            // Android requires versionCode to increase for an upgrade
            val apkCode = versionCodeOf(archive)
            val currentCode = try { versionCodeOf(pm.getPackageInfo(activity.packageName, 0)) } catch (_: Throwable) { 0L }
            if (apkCode <= currentCode) {
                log("apk versionCode $apkCode not > current $currentCode"); return false
            }
            log("verified newer apk name=$apkVersionName code=$apkCode")
            true
        } catch (t: Throwable) { log("verifyApkNewer failed", t); false }
    }

    private fun versionCodeOf(info: android.content.pm.PackageInfo): Long {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (_: Throwable) { 0L }
    }

    private fun currentVersionName(activity: Activity): String {
        return try {
            BuildConfig.VERSION_NAME.ifBlank {
                activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
            }
        } catch (t: Throwable) { log("versionName failed", t); BuildConfig.VERSION_NAME }
    }

    private fun findApkAssetUrl(assets: JSONArray?): String? {
        return try {
            if (assets == null) return null
            var firstApk: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                    // Prefer the explicitly-named release APK, fall back to any *.apk.
                    if (name.equals("app-release.apk", ignoreCase = true)) return url
                    if (firstApk == null) firstApk = url
                }
            }
            firstApk
        } catch (t: Throwable) { log("asset scan failed", t); null }
    }

    /** Strip leading v/V and anything after - or +. */
    fun normalizeVersion(raw: String): String {
        return try {
            var v = raw.trim()
            if (v.startsWith("v", ignoreCase = true)) v = v.substring(1).trim()
            val dash = v.indexOf('-'); if (dash >= 0) v = v.substring(0, dash)
            val plus = v.indexOf('+'); if (plus >= 0) v = v.substring(0, plus)
            v.trim()
        } catch (_: Throwable) { "" }
    }

    /** Numeric semver-style compare; remote strictly newer => true. Never throws. */
    fun isRemoteNewer(remote: String, current: String): Boolean {
        return try { compareVersions(normalizeVersion(remote), normalizeVersion(current)) > 0 }
        catch (_: Throwable) { false }
    }

    /** Compare dotted numeric versions; missing parts = 0. Returns -1/0/1. */
    fun compareVersions(a: String, b: String): Int {
        return try {
            val pa = numericParts(a); val pb = numericParts(b)
            val len = maxOf(pa.size, pb.size)
            for (i in 0 until len) {
                val x = pa.getOrElse(i) { 0 }; val y = pb.getOrElse(i) { 0 }
                if (x != y) return if (x > y) 1 else -1
            }
            0
        } catch (_: Throwable) { 0 }
    }

    private fun numericParts(version: String): List<Int> {
        return try {
            if (version.isBlank()) return listOf(0)
            version.split('.').map { part -> part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
        } catch (_: Throwable) { listOf(0) }
    }

    private fun log(message: String, t: Throwable? = null) {
        try {
            if (t != null) android.util.Log.e(TAG, message, t) else android.util.Log.w(TAG, message)
        } catch (_: Throwable) { /* ignore */ }
    }
}
