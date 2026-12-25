package com.metrowin.keyboard

import android.content.Context
import java.io.File

/** The last errors, kept on the phone only. Class names and code lines, never the message: it can hold what was typed. */
object ErrorLog {
    private const val MAX = 16_000
    private fun file(c: Context) = File(c.filesDir, "errors.txt")

    fun read(c: Context): String = runCatching { file(c).readText() }.getOrDefault("")
    fun clear(c: Context) { file(c).delete() }

    fun add(c: Context, t: Throwable) {
        runCatching {
            val trace = generateSequence(t) { it.cause }.take(3)
                .joinToString("\ncaused by ") { e -> e.javaClass.name + e.stackTrace.take(12).joinToString("") { "\n  at $it" } }
            file(c).writeText((java.time.Instant.now().toString() + " " + trace + "\n\n" + read(c)).take(MAX))
        }
    }
}
