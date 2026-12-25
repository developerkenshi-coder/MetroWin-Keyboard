package com.metrowin.keyboard.engine

import android.content.Context
import com.metrowin.keyboard.layout.LanguageLayout
import java.io.File
import java.io.InputStream

/** Everything the keyboard needs for one language: its word list, what the user has taught it, the blocklist, and the engines on top. */
class LanguageEngine(
    val layout: LanguageLayout,
    val dictionary: WordDictionary,
    val user: UserModel,
    val blocklist: Blocklist,
    private val userFile: File,
    seed: NextWordSeed = NextWordSeed.EMPTY,
) {
    val suggester = Suggester(dictionary, user, blocklist, layout.locale, seed, Corrector(KeyGrid.of(layout)))
    val swipe = SwipeDecoder(dictionary, user) { blocklist.contains(it) }

    /** Writes what was learned to the phone's storage, if anything changed. */
    @Synchronized fun save() {
        if (!user.dirty) return
        runCatching {
            userFile.parentFile?.mkdirs()
            val tmp = File(userFile.path + ".tmp")
            tmp.bufferedWriter().use { user.write(it) }
            keepDay(userFile, user, java.time.LocalDate.now().toEpochDay())
            // The file before this one is the safety copy. Nothing left to keep (words forgotten): no copy either.
            val spare = backupOf(userFile)
            if (user.isEmpty()) spare.delete() else if (userFile.length() > 0) userFile.copyTo(spare, overwrite = true)
            tmp.renameTo(userFile)
        }
    }

    /** Takes back what was learned from the day [from] on, as far as the copies on disk (a week) allow. */
    @Synchronized fun forgetSince(from: Long) {
        save()
        val old = days(userFile).filter { it.first >= from }
        val first = old.minByOrNull { it.first }?.second ?: return
        first.copyTo(userFile, overwrite = true)
        user.clear()
        first.bufferedReader().use { user.read(it) }
        old.forEach { it.second.delete() }
        backupOf(userFile).delete()
    }

    companion object {
        fun historyDir(userFile: File) = File(userFile.absoluteFile.parentFile!!.parentFile, "history")

        private fun days(userFile: File): List<Pair<Long, File>> = historyDir(userFile).listFiles().orEmpty()
            .filter { it.name.startsWith(userFile.name + ".") }.mapNotNull { f -> f.name.substringAfterLast('.').toLongOrNull()?.let { it to f } }

        /** Before the first save of a day, the file as it was is kept: that is what "forget today" goes back to. */
        internal fun keepDay(userFile: File, user: UserModel, today: Long) {
            val kept = days(userFile)
            if (user.forgot) { kept.forEach { it.second.delete() }; user.forgot = false; return }
            kept.filter { it.first < today - 7 }.forEach { it.second.delete() }
            val copy = File(historyDir(userFile).apply { mkdirs() }, "${userFile.name}.$today")
            if (copy.exists()) return
            if (userFile.exists()) userFile.copyTo(copy) else copy.createNewFile()
        }

        fun dictionaryFile(c: Context, id: String) = File(File(c.filesDir, "dictionaries").apply { mkdirs() }, "$id.txt")
        fun userFile(c: Context, id: String) = File(File(c.filesDir, "user").apply { mkdirs() }, "$id.txt")

        private fun backupOf(file: File) = File(file.path + ".bak")

        /** Reads what was learned; a file that is missing or gives nothing (damaged) is replaced by the safety copy. */
        internal fun readUser(file: File, user: UserModel) {
            for (f in listOf(file, backupOf(file))) {
                if (f.exists()) runCatching { f.bufferedReader().use { user.read(it) } }
                if (!user.isEmpty()) return
            }
        }

        fun load(c: Context, layout: LanguageLayout, customBlocked: String): LanguageEngine {
            val dictId = layout.dictionaryId
            val imported = dictionaryFile(c, dictId)
            val dictionary = runCatching {
                val reader = if (imported.exists()) imported.bufferedReader() else c.assets.open("dictionaries/$dictId.txt").bufferedReader()
                reader.use { WordDictionary.parse(it, layout.locale) }
            }.getOrDefault(WordDictionary.EMPTY)
            val blocklist = Blocklist()
            runCatching { c.assets.open("blocklists/${layout.locale.language}.txt").bufferedReader().use { blocklist.add(Blocklist.parse(it.readText())) } }
            blocklist.add(Blocklist.parse(customBlocked))
            val file = userFile(c, layout.id)
            val user = UserModel()
            readUser(file, user)
            val seed = runCatching { c.assets.open("bigrams/$dictId.txt").bufferedReader().use { NextWordSeed.parse(it) } }.getOrDefault(NextWordSeed.EMPTY)
            return LanguageEngine(layout, dictionary, user, blocklist, file, seed)
        }

        /** Saves a word list for [dictId]. Returns the number of words, or 0 if the file held no words (nothing is saved then). */
        fun importDictionary(c: Context, dictId: String, locale: java.util.Locale, input: InputStream): Int {
            val parsed = input.bufferedReader().use { WordDictionary.parse(it, locale) }
            if (parsed.size == 0) return 0
            // Save the text again in the simple "word<TAB>count" shape, so any input format ends up the same on disk.
            val out = File(dictionaryFile(c, dictId).path + ".tmp")
            out.bufferedWriter().use { w -> for (i in 0 until parsed.size) w.append(parsed.wordAt(i)).append('\t').append(parsed.freqAt(i).toString()).append('\n') }
            out.renameTo(dictionaryFile(c, dictId))
            return parsed.size
        }

        fun removeImportedDictionary(c: Context, dictId: String) = dictionaryFile(c, dictId).delete()
    }
}
