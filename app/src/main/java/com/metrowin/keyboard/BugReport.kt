package com.metrowin.keyboard

import android.Manifest
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.metrowin.keyboard.integration.LauncherLink
import java.io.File

/**
 * The bug ticket, as in MetroWin Launcher: the mail the user sends to the author, with what they wrote and the last lines of the log of
 * the app. Android only lets an app read its own log, so the file holds nothing of other apps. The mail is only prepared; the user sends it.
 */
object BugReport {
    const val TO = "developerkenshi@gmail.com"
    const val SUBJECT = "TICKET BUG REPORT METROWIN KEYBOARD"
    private const val LOG_LINES = 8000
    private const val LOG_NAME = "metrowin-keyboard-log.txt"
    private const val ANR_CHARS = 20_000

    /** The tags that print the message of an error, which can hold what was typed: left out. [ErrorLog] has the same errors without it. */
    private val SILENCED = listOf("AndroidRuntime", "System.err", "MetroWinIME", "Translator").map { "$it:S" }

    /** The app and the phone: the first lines of the mail's facts and of the log. */
    fun about(c: Context): String {
        val info = runCatching { c.packageManager.getPackageInfo(c.packageName, 0) }.getOrNull()
        return "MetroWin Keyboard ${info?.versionName.orEmpty()} (${info?.let(PackageInfoCompat::getLongVersionCode) ?: 0})\n" +
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n${Build.MANUFACTURER} ${Build.MODEL}"
    }

    /** What the keyboard works with, so the first questions of a ticket are already answered. In English: the author reads it. */
    private fun status(c: Context): String {
        fun secure(key: String) = Settings.Secure.getString(c.contentResolver, key).orEmpty()
        val imm = c.getSystemService(InputMethodManager::class.java)
        return listOf(
            "Keyboard enabled" to imm.enabledInputMethodList.any { it.packageName == c.packageName },
            "Keyboard in use" to secure(Settings.Secure.DEFAULT_INPUT_METHOD).startsWith("${c.packageName}/"),
            "Microphone" to (c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED),
            "Colour service" to secure(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).contains("${c.packageName}/"),
            "MetroWin Launcher" to LauncherLink.isInstalled(c),
        ).joinToString("\n") { (name, on) -> "$name: ${if (on) "yes" else "no"}" } + "\nLanguages: " + KeyboardApp.of(c).prefs.languages.joinToString()
    }

    /** The mail: to the author, with the words of the user, the facts and, when there is one, the [log] attached. */
    fun mail(c: Context, description: String, log: Uri?): Intent {
        val send = Intent(Intent.ACTION_SEND).setType("message/rfc822")
            .putExtra(Intent.EXTRA_EMAIL, arrayOf(TO))
            .putExtra(Intent.EXTRA_SUBJECT, SUBJECT)
            .putExtra(Intent.EXTRA_TEXT, "${description.trim()}\n\n---\n${about(c)}\n${status(c)}\n")
        if (log != null) {
            send.putExtra(Intent.EXTRA_STREAM, log).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri("", log)
        }
        return send
    }

    /** Blocking. Writes the log of the app, its last errors and its last freeze in a file to attach; null when the log cannot be read. */
    fun log(c: Context): Uri? = runCatching {
        val process = ProcessBuilder(listOf("logcat", "-d", "-v", "threadtime", "-t", "$LOG_LINES") + SILENCED + "*:V").redirectErrorStream(true).start()
        // Reading to the end is the wait: logcat -d stops by itself.
        val lines = process.inputStream.bufferedReader().use { it.readText() }
        val file = File(File(c.cacheDir, "shared").apply { mkdirs() }, LOG_NAME)
        file.writeText("${about(c)}\n\n$lines\n--- last errors ---\n${ErrorLog.read(c)}\n--- last anr ---\n${lastAnr(c).orEmpty()}\n")
        FileProvider.getUriForFile(c, "${c.packageName}.files", file)
    }.getOrNull()

    /** The last time Android ended the app because it did not answer (kept by Android since version 11): when, why, and where it was stuck. */
    private fun lastAnr(c: Context): String? = runCatching {
        if (Build.VERSION.SDK_INT < 30) return null
        val exit = c.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 16)
            .firstOrNull { it.reason == ApplicationExitInfo.REASON_ANR } ?: return null
        val trace = exit.traceInputStream?.bufferedReader()?.use { it.readText() }.orEmpty()
        "${java.util.Date(exit.timestamp)} ${exit.description.orEmpty()}\n${stuckStacks(trace)}".take(ANR_CHARS)
    }.getOrNull()

    /** The stack of the main thread of an ANR [trace] and, when it waits for a lock, of the thread that holds it. */
    fun stuckStacks(trace: String): String {
        val threads = trace.split(Regex("\n\\s*\n")).map { it.trim() }
        val main = threads.firstOrNull { it.startsWith("\"main\" ") } ?: return ""
        val holder = Regex("held by thread (\\d+)").find(main)?.groupValues?.get(1)
        val other = holder?.let { id ->
            val tid = Regex("\\btid=$id\\b")
            threads.firstOrNull { it.startsWith("\"") && tid.containsMatchIn(it.substringBefore('\n')) }
        }
        return listOfNotNull(main, other).joinToString("\n\n")
    }
}
