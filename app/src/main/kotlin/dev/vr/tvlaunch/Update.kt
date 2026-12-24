package dev.vr.tvlaunch

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * New versions from this project's GitHub releases. Looks once a day and installs nothing by itself: Android asks
 * first, and only accepts an APK signed with the same key as this one.
 */
class Update : BroadcastReceiver() {
    /** The installer's answer: its confirmation screen to show, or how it ended. */
    override fun onReceive(c: Context, i: Intent) {
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val ask = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                prompt = ask; onPrompt()
            }
            // Done, declined, or an older try being cleared away: nothing to tell.
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> {}
            else -> onFail()
        }
    }

    companion object {
        const val LATEST = "https://api.github.com/repos/thevrus/lil-launcher/releases/latest"
        private const val FILES = "https://github.com/thevrus/lil-launcher/releases/download/"
        private const val TAG = "update_tag"
        private const val AT = "update_checked"
        private const val APK = "update_url"
        private val EVERY = TimeUnit.DAYS.toMillis(1)

        /** Android's confirmation screen, kept until Home is in front so that it never covers a film. */
        var prompt: Intent? = null
        /** Both are called on the main thread. */
        var onPrompt: () -> Unit = {}
        var onFail: () -> Unit = {}

        private fun prefs(c: Context) = c.getSharedPreferences("launcher", Context.MODE_PRIVATE)

        fun due(c: Context) = System.currentTimeMillis() - prefs(c).getLong(AT, 0) !in 0 until EVERY

        /** Remembers the newest release from GitHub's [json] answer. */
        fun remember(c: Context, json: org.json.JSONObject) {
            if (json.optString("tag_name").isEmpty()) return
            prefs(c).edit().putLong(AT, System.currentTimeMillis()).apply()
            val files = json.optJSONArray("assets") ?: return
            val apk = (0 until files.length()).map { files.getJSONObject(it).optString("browser_download_url") }
                .firstOrNull { it.startsWith(FILES) && it.endsWith(".apk") } ?: return
            prefs(c).edit().putString(TAG, json.optString("tag_name").removePrefix("v")).putString(APK, apk).apply()
        }

        /** The version waiting to be installed, or null when this is the newest one known. */
        fun ready(c: Context): String? {
            val new = prefs(c).getString(TAG, null) ?: return null
            val mine = c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: return null
            return new.takeIf { newer(it, mine) }
        }

        private fun newer(a: String, b: String): Boolean {
            val x = a.split('.').map { it.toIntOrNull() ?: return false }; val y = b.split('.').map { it.toIntOrNull() ?: return false }
            for (i in 0 until maxOf(x.size, y.size)) { val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }; if (d != 0) return d > 0 }
            return false
        }

        /** Downloads straight into an install session, then hands over to Android's prompt. Blocks; throws when it fails. */
        fun install(c: Context, progress: (Int) -> Unit) {
            val url = prefs(c).getString(APK, null)!!
            val installer = c.packageManager.packageInstaller
            installer.mySessions.forEach { try { installer.abandonSession(it.sessionId) } catch (_: Exception) { } }  // left over from a cut-off try
            val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(c.packageName) })
            try {
                installer.openSession(id).use { s ->
                    val http = URL(url).openConnection() as HttpURLConnection
                    http.connectTimeout = 8000; http.readTimeout = 15_000
                    try {
                        val size = http.contentLengthLong
                        s.openWrite("apk", 0, size).use { out ->
                            http.inputStream.use { src ->
                                val buf = ByteArray(64 * 1024); var done = 0L; var last = -1
                                while (true) {
                                    val n = src.read(buf); if (n < 0) break
                                    out.write(buf, 0, n); done += n
                                    val p = if (size > 0) (done * 100 / size).toInt() else 0
                                    if (p != last) { last = p; progress(p) }
                                }
                            }
                            s.fsync(out)
                        }
                    } finally { http.disconnect() }
                    // Mutable, because the installer adds its answer to the intent.
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                    s.commit(PendingIntent.getBroadcast(c, 1, Intent(c, Update::class.java), flags).intentSender)
                }
            } catch (e: Exception) { try { installer.abandonSession(id) } catch (_: Exception) { }; throw e }
        }
    }
}
