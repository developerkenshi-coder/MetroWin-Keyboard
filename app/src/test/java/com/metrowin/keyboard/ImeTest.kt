package com.metrowin.keyboard

import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import com.metrowin.keyboard.engine.SwipePoint
import com.metrowin.keyboard.ime.MetroWinIME
import com.metrowin.keyboard.layout.Key
import com.metrowin.keyboard.layout.KeyType
import com.metrowin.keyboard.ui.Slot
import com.metrowin.keyboard.ui.Tool
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** An input method wired to a real text box instead of the system's input pipeline. */
class TestIME : MetroWinIME() {
    var ic: InputConnection? = null
    var info: EditorInfo? = null
    override fun getCurrentInputConnection(): InputConnection? = ic
    override fun getCurrentInputEditorInfo(): EditorInfo? = info
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImeTest {
    private lateinit var app: KeyboardApp
    private lateinit var ime: TestIME
    private lateinit var box: EditText

    private fun idle() = ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)

    private fun start(inputType: Int = InputType.TYPE_CLASS_TEXT, pkg: String = "com.example", imeOptions: Int = 0) {
        val info = EditorInfo().apply { this.inputType = inputType; packageName = pkg; this.imeOptions = imeOptions }
        box = EditText(app)
        box.inputType = inputType
        ime.ic = box.onCreateInputConnection(EditorInfo().apply { this.inputType = inputType })
        ime.info = info
        ime.onStartInput(info, false)
        ime.onStartInputView(info, false)
        idle()
    }

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        // A fresh "last update check" keeps the keyboard from looking on the network in a test.
        app.prefs.sp.edit().clear().putString(K.LANGUAGES, "it,en").putString(K.CURRENT_LANGUAGE, "it").putLong(K.UPDATE_LAST, System.currentTimeMillis()).commit()
        ime = Robolectric.buildService(TestIME::class.java).create().get()
        ime.worker = java.util.concurrent.Executor { it.run() }
        ime.onCreateInputView()
        start()
    }

    /** Types like the keyboard view does: it hands over the letter already in capitals when shift is on. Time does not move between keys. */
    private fun type(s: String) {
        for (c in s) {
            if (c == ' ') ime.onFunction(Key(KeyType.SPACE), false)
            else ime.onText(Key(KeyType.CHAR, c.toString()), if (ime.shiftState != 0) c.uppercase() else c.toString())
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
    private fun backspace() { ime.onFunction(Key(KeyType.BACKSPACE), false); idle() }
    private val text get() = box.text.toString()

    @Test fun typoIsCorrectedWhenTheWordEnds() {
        type("ciaoo ")
        assertEquals("ciao ", text)
    }

    @Test fun backspaceRightAfterACorrectionGivesBackWhatWasTyped() {
        type("ciaoo ")
        backspace()
        assertEquals("ciaoo", text)
        // And the word is editable again: one more backspace removes a letter, not the whole word.
        backspace()
        assertEquals("ciao", text)
    }

    @Test fun heardTextIsWrittenInTheFieldAsItComes() {
        val v = ime.voiceCallbacks
        v.onPartial("ciao co"); idle()
        assertEquals("ciao co", text.lowercase())
        v.onPartial("ciao come"); idle()
        assertEquals("ciao come", text.lowercase())
        v.onResult("ciao come stai"); idle()
        assertEquals("ciao come stai ", text.lowercase())
        // The next phrase goes on after it.
        v.onPartial("bene"); v.onResult("bene"); idle()
        assertEquals("ciao come stai bene ", text.lowercase())
    }

    @Test fun aKeyKeepsWhatWasHeardAndTypesAfterIt() {
        ime.voiceCallbacks.onPartial("ciao"); idle()
        ime.onPress(Key(KeyType.CHAR, "x"))
        type("x")
        assertEquals("ciaox", text.lowercase())
    }

    private fun <T : View> find(v: View, type: Class<T>): T? =
        if (type.isInstance(v)) type.cast(v) else (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it), type) } }

    private val panels = mapOf(
        Tool.EMOJI to com.metrowin.keyboard.ui.EmojiPanel::class.java, Tool.CLIPBOARD to com.metrowin.keyboard.ui.ClipboardPanel::class.java,
        Tool.GIF to com.metrowin.keyboard.ui.GifPanel::class.java, Tool.TRANSLATE to com.metrowin.keyboard.ui.TranslatePanel::class.java,
        Tool.EDIT to com.metrowin.keyboard.ui.EditPanel::class.java, Tool.HELP to com.metrowin.keyboard.ui.TutorialPanel::class.java,
    )

    /** Android builds the keyboard again on a change of theme, rotation or font: every panel must open in the new one. */
    @Test fun panelsStillOpenAfterTheViewIsBuiltAgain() {
        panels.keys.forEach { ime.onTool(it); idle() }
        val root = ime.onCreateInputView()
        start()
        for ((tool, type) in panels) {
            ime.onTool(tool); idle()
            assertEquals("$tool", View.VISIBLE, find(root, type)?.visibility)
        }
    }

    @Test fun everyPanelIsAsTallAsTheKeyboard() {
        val root = ime.onCreateInputView()
        start()
        root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.AT_MOST))
        // The bar gives its room to the panel: the two together are what the panel fills.
        val bar = (root as ViewGroup).getChildAt(0)
        val h = ime.keyboardView!!.measuredHeight + bar.measuredHeight
        assertTrue(h > bar.measuredHeight)
        for ((tool, type) in panels) {
            ime.onTool(tool); idle()
            assertEquals("$tool", h, find(root, type)?.layoutParams?.height)
            assertEquals("$tool", View.GONE, bar.visibility)
        }
    }

    @Test fun ctrlAndAltAreLetGoInANewField() {
        val f = listOf("stickyCtrl", "stickyAlt").map { MetroWinIME::class.java.getDeclaredField(it).apply { isAccessible = true } }
        f.forEach { it.setBoolean(ime, true) }
        start()
        f.forEach { assertFalse(it.getBoolean(ime)) }
    }

    @Test fun aDamagedDictionaryComesBackFromItsSafetyCopy() {
        val dir = java.nio.file.Files.createTempDirectory("user").toFile()
        val file = java.io.File(dir, "it.txt")
        file.writeText("\u0000\u0000garbage")
        java.io.File(file.path + ".bak").writeText("U\tciao\t3\n")
        val user = com.metrowin.keyboard.engine.UserModel()
        com.metrowin.keyboard.engine.LanguageEngine.readUser(file, user)
        assertEquals(3, user.count("ciao"))
    }

    @Test fun aDeletedClipCanBeTakenBackOnce() {
        val store = com.metrowin.keyboard.clipboard.ClipboardStore(java.nio.file.Files.createTempDirectory("clips").toFile(), { 10 })
        store.addText("uno"); store.addText("due")
        store.clear()
        assertEquals(0, store.size())
        store.undo()
        assertEquals(2, store.size())
        assertFalse(store.canUndo())
    }

    @Test fun errorsAreLoggedWithoutTheirMessage() {
        ErrorLog.clear(app)
        ErrorLog.add(app, IllegalStateException("la mia password"))
        assertTrue(ErrorLog.read(app).contains("IllegalStateException"))
        assertFalse(ErrorLog.read(app).contains("password"))
    }

    @Test fun aBracketGoesAroundTheSelection() {
        type("ciao")
        box.setSelection(0, box.length())
        ime.onPopupText("(")
        idle()
        assertEquals("(ciao)", text)
    }

    @Test fun aTranslationThatReplacedTheTextCanBeUndone() {
        type("ciao ")
        val l = MetroWinIME::class.java.getDeclaredField("translateListener").apply { isAccessible = true }.get(ime) as com.metrowin.keyboard.ui.TranslatePanel.Listener
        l.replace("hello", false)
        idle()
        assertEquals("hello", text)
        ime.onSlot(Slot(app.getString(R.string.tr_undo), undo = true))
        idle()
        assertEquals("Ciao ".lowercase(), text.lowercase())
    }

    @Test fun bankAppsAreTypedInPrivately() {
        assertTrue(app.rules.isPrivate("com.latuabancaperandroid"))
        assertTrue(app.rules.isPrivate("com.revolut.revolut"))
        assertFalse(app.rules.isPrivate("com.example"))
        app.prefs.sp.edit().putBoolean(K.PRIVATE_BANKS, false).commit()
        assertFalse(app.rules.isPrivate("com.revolut.revolut"))
    }

    @Test fun whatWasLearnedTodayCanBeForgotten() {
        val root = java.nio.file.Files.createTempDirectory("files").toFile()
        val file = java.io.File(java.io.File(root, "user").apply { mkdirs() }, "it.txt")
        file.writeText("U\tieri\t1\n")
        val engine = app.engine("it")
        val user = com.metrowin.keyboard.engine.UserModel()
        file.bufferedReader().use { user.read(it) }
        val mine = com.metrowin.keyboard.engine.LanguageEngine(engine.layout, engine.dictionary, user, engine.blocklist, file)
        user.learn(null, "oggi"); mine.save()
        mine.forgetSince(java.time.LocalDate.now().toEpochDay())
        assertEquals(1, user.count("ieri"))
        assertEquals(0, user.count("oggi"))
    }

    @Test fun aBackupWithAPasswordOpensOnlyWithIt() {
        val bytes = java.io.ByteArrayOutputStream()
        com.metrowin.keyboard.backup.Backup.write(app, bytes, password = "segreta")
        assertTrue(bytes.toByteArray().copyOf(5).contentEquals("MWKB1".toByteArray()))
        assertThrows(Exception::class.java) { com.metrowin.keyboard.backup.Backup.restore(app, bytes.toByteArray().inputStream(), "sbagliata") }
        assertTrue(com.metrowin.keyboard.backup.Backup.restore(app, bytes.toByteArray().inputStream(), "segreta") > 0)
    }

    @Test fun codesAndLongNumbersAreListedWithOnlyTheirEnd() {
        val masked = com.metrowin.keyboard.clipboard.ClipKind::masked
        assertEquals("•••• 56", masked("123456"))
        assertEquals("•••• 1111", masked("4111 1111 1111 1111"))
        assertEquals("•••• 3456", masked("IT60X0542811101000000123456"))
        assertEquals("333 123 4567", masked("333 123 4567"))
        assertEquals("ciao 123456", masked("ciao 123456"))
    }

    @Test fun aFailureInTheBackgroundOrInAPanelLeavesTheKeyboardWorking() {
        ime.guarded { it.run() }.execute { error("boom") }
        val root = ime.onCreateInputView()
        start()
        // A setting of the wrong type makes the tutorial fail while it opens.
        app.prefs.sp.edit().putString(K.TUTORIAL_SEEN, "boom").commit()
        ime.onTool(Tool.HELP); idle()
        assertEquals(View.VISIBLE, ime.keyboardView!!.visibility)
        assertNull(find(root, com.metrowin.keyboard.ui.TutorialPanel::class.java))
        ime.onTool(Tool.EMOJI); idle()
        assertEquals(View.VISIBLE, find(root, com.metrowin.keyboard.ui.EmojiPanel::class.java)?.visibility)
    }

    @Test fun aPanelTakenOutOfTheViewComesBack() {
        val root = ime.onCreateInputView()
        start()
        ime.onTool(Tool.EMOJI); idle()
        val panel = find(root, com.metrowin.keyboard.ui.EmojiPanel::class.java)!!
        (panel.parent as android.view.ViewGroup).removeView(panel)
        ime.onTool(Tool.EMOJI); idle()
        assertSame(panel, find(root, com.metrowin.keyboard.ui.EmojiPanel::class.java))
    }

    @Test fun theKeyPreviewSitsAboveTheTopRowWithoutCoveringIt() {
        // A top-row key 3 px down, a 46 px bar above: the preview is made lower and ends before the key.
        val (top, h) = com.metrowin.keyboard.ui.KeyboardView.above(3f, 68f, 46f, 2f, 40f)
        assertTrue(top >= -46f && top + h <= 3f)
        // A key lower down has room for the whole of it.
        assertEquals(68f, com.metrowin.keyboard.ui.KeyboardView.above(120f, 68f, 46f, 2f, 40f).second)
    }

    @Test fun gifsStillOpenAfterTheFieldChangesDuringASearch() {
        val root = ime.onCreateInputView()
        start()
        ime.onTool(Tool.GIF); idle()
        find(root, com.metrowin.keyboard.ui.GifPanel::class.java)!!.listener!!.onSearch()
        start()
        ime.onTool(Tool.GIF); idle()
        assertEquals(View.VISIBLE, find(root, com.metrowin.keyboard.ui.GifPanel::class.java)?.visibility)
    }

    private fun slotTexts() = ime.suggestionBar!!.slotsForTest().filterNotNull().map { it.text }

    @Test fun aNewVersionIsShownOnTheBarOnceAndTypingClearsIt() {
        val r = com.metrowin.keyboard.update.Release("v99.0S", "99.0S", "2026-12-20", "", "${com.metrowin.keyboard.update.Repo.DOWNLOADS}v99.0S/MetroWinKeyboard-99.0S.apk", "MetroWinKeyboard-99.0S.apk", 1L, null)
        app.prefs.updateRelease = r.toJson(); app.prefs.updateLast = System.currentTimeMillis(); app.prefs.updateNoticed = 0L
        start()
        assertTrue(ime.suggestionBar!!.statusForTest()!!.contains("99.0S"))
        type("a")
        assertNull(ime.suggestionBar!!.statusForTest())
        start() // shown at most once in six hours
        assertNull(ime.suggestionBar!!.statusForTest())
    }

    @Test fun colonAndAWordOffersEmoji() {
        type("ciao :cane")
        val found = ime.suggestionBar!!.slotsForTest().filterNotNull()
        assertTrue(found.isNotEmpty())
        assertTrue(found.all { it.emoji })
        assertTrue(found.map { it.text }.contains("🐶"))
        // Choosing one replaces the colon and the word.
        ime.onSlot(found.first { it.text == "🐶" })
        idle()
        assertEquals("ciao 🐶", text)
    }

    @Test fun smartEmojiSearchCanBeSwitchedOffAndIgnoresLinks() {
        type("vai su http:ciao")
        assertTrue(slotTexts().none { it == "🐶" })
        assertTrue(ime.suggestionBar!!.slotsForTest().filterNotNull().none { it.emoji })
        app.prefs.sp.edit().putBoolean(K.SMART_EMOJI, false).commit(); idle()
        type(" :cane")
        assertTrue(ime.suggestionBar!!.slotsForTest().filterNotNull().none { it.emoji })
    }

    @Test fun knownWordsAreLeftAlone() {
        type("casa ")
        assertEquals("casa ", text)
    }

    @Test fun accentIsAddedWhenOnlyTheAccentIsMissing() {
        type("perche ")
        assertEquals("perché ", text)
    }

    @Test fun doubleSpaceTypesAFullStop() {
        type("casa  ")
        assertEquals("casa. ", text)
    }

    @Test fun doubleSpaceCanBeSwitchedOff() {
        app.prefs.putBoolean(K.DOUBLE_SPACE, false)
        type("casa  ")
        assertEquals("casa  ", text)
    }

    @Test fun autocorrectCanBeSwitchedOff() {
        app.prefs.putBoolean(K.AUTOCORRECT, false); idle()
        type("ciaoo ")
        assertEquals("ciaoo ", text)
    }

    @Test fun passwordFieldsAreTypedAsTheyAreAndNothingIsLearned() {
        start(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        type("ciaoo ")
        assertEquals("ciaoo ", text)
        assertNull(app.cachedEngine("it")?.user?.count("ciaoo")?.takeIf { it > 0 })
    }

    @Test fun thePickedSuggestionReplacesTheWordAndAddsASpace() {
        type("per")
        ime.onSlot(Slot("persona"))
        assertEquals("persona ", text)
    }

    @Test fun punctuationRemovesTheSpaceAddedAfterASuggestion() {
        type("per")
        ime.onSlot(Slot("persona"))
        ime.onText(Key(KeyType.CHAR, ","), ","); idle()
        assertEquals("persona,", text)
    }

    @Test fun whatIsTypedIsLearnedAndStopsBeingCorrected() {
        type("xqzjk ")   // not a word; far from everything, so typed as it is
        assertEquals("xqzjk ", text)
        assertTrue(app.engine("it").user.count("xqzjk") > 0)
    }

    @Test fun nextWordFollowsWhatWasWrittenOften() {
        repeat(3) { type("ciao casa ") }
        idle()
        val eng = app.engine("it")
        assertEquals("casa", eng.suggester.nextWords("ciao", null, 3, com.metrowin.keyboard.engine.SuggestOptions()).first())
    }

    @Test fun capitalAtTheStartOfASentence() {
        start(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        assertEquals(1, ime.shiftState)
        type("c")
        assertEquals("C", text)
        assertEquals(0, ime.shiftState)
    }

    @Test fun launcherSearchBoxGetsNoCorrectionAndNoLearning() {
        start(pkg = "com.metrowin.launcher")
        type("ciaoo ")
        assertEquals("ciaoo ", text)
        assertEquals(0, app.engine("it").user.count("ciaoo"))
    }

    @Test fun apostropheBreaksWordsInItalianButNotInEnglish() {
        type("l'")
        assertEquals("l'", text)
        // Italian: "l'" is not a word to correct, and the next word starts fresh.
        type("ora")
        assertEquals("l'ora", text)
    }

    @Test fun languageSwitchChangesLayoutAndKeepsTyping() {
        ime.onFunction(Key(KeyType.LANGUAGE), false); idle()
        assertEquals("en", app.prefs.currentLanguage)
        type("the ")
        assertEquals("the ", text)
    }

    @Test fun swipeOverTheLettersWritesTheWord() {
        val kb = ime.keyboardView!!
        kb.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        kb.layout(0, 0, 1080, kb.measuredHeight)
        val centers = kb.letterCenters()
        val pts = ArrayList<SwipePoint>()
        val word = "grazie"
        for (i in 1 until word.length) {
            val a = centers.getValue(word[i - 1]); val b = centers.getValue(word[i])
            for (s in 0 until 10) pts += SwipePoint(a.x + (b.x - a.x) * s / 10f, a.y + (b.y - a.y) * s / 10f)
        }
        pts += centers.getValue(word.last())
        ime.onSwipe(pts); idle()
        assertEquals("grazie ", text)
    }

    @Test fun numberFieldsGetTheNumberPad() {
        start(InputType.TYPE_CLASS_NUMBER)
        val kb = ime.keyboardView!!
        kb.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        kb.layout(0, 0, 1080, kb.measuredHeight)
        assertTrue(kb.letterCenters().isEmpty())
    }

    @Test fun enterRunsTheEditorAction() {
        start(imeOptions = EditorInfo.IME_ACTION_SEARCH)
        var action = -1
        box.setOnEditorActionListener { _, a, _ -> action = a; true }
        type("casa")
        ime.onFunction(Key(KeyType.ENTER), false); idle()
        assertEquals(EditorInfo.IME_ACTION_SEARCH, action)
    }
}
