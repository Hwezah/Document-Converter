package com.hwezah.folio

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.IntentCompat
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Keeps Folio current: every push to main publishes Folio.apk and version.json on the "folio-latest"
 * release. While Folio is open it reads version.json every few minutes; a newer build downloads in the
 * background (the bar shows progress), then installs through Android's package installer — on its own
 * as soon as Folio is left, or straight away with Install.
 *
 * Once Folio has installed one of its own updates it is the app's installer, and from Android 12 on
 * the following updates go in without a prompt.
 */
class Updater(private val activity: Activity, private val onState: (JSONObject) -> Unit) {
    private val base = "https://github.com/Hwezah/Document-Converter/releases/download/folio-latest"
    private val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
    private val main = Handler(Looper.getMainLooper())
    private var lastCheck = 0L
    private var busy = false
    private var retries = 0
    private var name = ""
    private var summary = ""
    /** The newest build downloaded and ready. */
    private var ready: File? = null
    /** Android's "Install this update?" screen, when it wants the user to confirm. */
    var confirm: Intent? = null
    private var foreground = false
    var state: JSONObject? = null
        private set

    init { current = this }

    private fun tell(s: String, pct: Int = -1, message: String = "") {
        val j = JSONObject().put("state", s).put("name", name).put("summary", summary).put("pct", pct).put("message", message)
        state = if (s == "none") null else j
        activity.runOnUiThread { onState(j) }
    }

    val currentCode: Long
        get() = activity.packageManager.getPackageInfo(activity.packageName, 0).longVersionCode

    val currentName: String
        get() = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: "?"

    fun check(manual: Boolean = false) {
        val now = System.currentTimeMillis()
        if (busy || (!manual && now - lastCheck < 60_000)) return
        val s = state?.optString("state")
        if (s == "installing" || (s == "ready" && !manual)) return
        lastCheck = now
        busy = true
        Thread {
            try {
                val info = JSONObject(get("$base/version.json").decodeToString())
                val code = info.getLong("versionCode")
                if (code <= currentCode) {
                    if (manual) toast("Folio is up to date")
                    if (state != null) tell("none")
                    dir.listFiles()?.forEach { it.delete() }
                    return@Thread
                }
                name = "build ${code - 100}"
                summary = info.optString("summary")
                val apk = File(dir, "Folio-$code.apk")
                if (!apk.exists() || apk.length() != info.optLong("size", -1)) download(apk)
                // Every APK is a zip, starting "PK"; anything else is an error page.
                val head = ByteArray(2).also { b -> apk.inputStream().use { it.read(b) } }
                if (head[0] != 'P'.code.toByte() || head[1] != 'K'.code.toByte()) { apk.delete(); error("the file wasn't an app") }
                retries = 0
                ready = apk
                tell("ready")
                // Left Folio while it downloaded: install now.
                if (!foreground) main.post { install() }
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                // Each push replaces the release's files, so for a minute or so the link answers 404.
                val why = if ("404" in msg) "the build was still being published" else msg.ifBlank { "network" }
                if (manual && state == null) toast("Couldn't check for updates: $why")
                if (state != null) {
                    tell("failed", message = why.take(80))
                    // Tries again by itself, up to 3 times a minute apart.
                    if (++retries <= 3) main.postDelayed({ if (state?.optString("state") == "failed") check(manual = true) }, 60_000)
                }
            } finally {
                busy = false
            }
        }.start()
    }

    private fun download(apk: File) {
        tell("downloading", 0)
        val tmp = File(dir, "download.tmp")
        val c = open("$base/Folio.apk")
        val total = c.contentLengthLong
        var done = 0L
        var said = -1
        c.inputStream.use { input ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    val pct = if (total > 0) (done * 100 / total).toInt() else -1
                    if (pct != said) { said = pct; tell("downloading", pct) }
                }
            }
        }
        if (!tmp.renameTo(apk)) error("couldn't save the update")
    }

    /** Folio came to the front. */
    fun resume() {
        foreground = true
        // Back from "Allow installs from Folio".
        if (state?.optString("state") == "permission" && activity.packageManager.canRequestPackageInstalls()) install()
        // A prompt that couldn't show while Folio was in the background.
        confirm?.let { if (state?.optString("state") == "installing") show(it) }
    }

    /** Folio left the screen: a downloaded update goes in now, so it's there next time. */
    fun pause() {
        foreground = false
        if (state?.optString("state") == "ready") install()
    }

    /** The bar's Install / Retry. */
    fun installReady() {
        when {
            confirm != null && state?.optString("state") == "installing" -> show(confirm!!)
            ready?.exists() == true -> install()
            else -> check(manual = true)
        }
    }

    private fun install() {
        val apk = ready?.takeIf { it.exists() } ?: return
        val pm = activity.packageManager
        if (!pm.canRequestPackageInstalls()) {
            if (!foreground) return
            // Android asks once: "Allow installs from Folio".
            tell("permission")
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
            return
        }
        tell("installing")
        Thread {
            try {
                val installer = pm.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                val id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    session.openWrite("folio.apk", 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    val pending = PendingIntent.getBroadcast(activity, id, Intent(activity, UpdateReceiver::class.java), flags)
                    session.commit(pending.intentSender)
                }
            } catch (e: Exception) {
                tell("failed", message = "couldn't install: ${e.message}".take(80))
            }
        }.start()
    }

    internal fun answer(intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                // Shown now if Folio is open, otherwise when it next comes to the front.
                if (foreground) confirm?.let { show(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> { confirm = null; tell("none") }
            else -> {
                confirm = null
                tell("failed", message = (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "install cancelled").take(80))
            }
        }
    }

    private fun show(i: Intent) = activity.runOnUiThread {
        runCatching { activity.startActivity(Intent(i).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun open(url: String): HttpURLConnection {
        var u = URL(url)
        repeat(5) {
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000
            c.readTimeout = 60_000
            c.setRequestProperty("User-Agent", "Folio-Updater")
            when (c.responseCode) {
                in 300..399 -> u = URL(u, c.getHeaderField("Location"))
                200 -> return c
                else -> error("HTTP ${c.responseCode}")
            }
        }
        error("too many redirects")
    }

    private fun get(url: String): ByteArray = open(url).inputStream.use { it.readBytes() }

    private fun toast(msg: String) = activity.runOnUiThread { Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show() }

    companion object {
        @Volatile var current: Updater? = null
    }
}

/** Android's answer from the package installer. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Updater.current?.answer(intent)
    }
}
