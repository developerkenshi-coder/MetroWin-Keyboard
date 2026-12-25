package com.metrowin.keyboard.ime

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.metrowin.keyboard.AppRules
import com.metrowin.keyboard.K
import com.metrowin.keyboard.KeyboardApp
import com.metrowin.keyboard.R
import com.metrowin.keyboard.clipboard.ClipItem
import com.metrowin.keyboard.emoji.EmojiData
import com.metrowin.keyboard.emoji.EmojiIndex
import com.metrowin.keyboard.engine.Polyglot
import com.metrowin.keyboard.engine.Snippets
import com.metrowin.keyboard.engine.LanguageEngine
import com.metrowin.keyboard.engine.SuggestOptions
import com.metrowin.keyboard.calibration.Bias
import com.metrowin.keyboard.calibration.Calibrator
import com.metrowin.keyboard.calibration.LiveCalibrator
import com.metrowin.keyboard.calibration.LiveTap
import com.metrowin.keyboard.engine.SwipePoint
import com.metrowin.keyboard.engine.Text
import com.metrowin.keyboard.engine.WordSuggestions
import com.metrowin.keyboard.feedback.Feedback
import com.metrowin.keyboard.gif.GifItem
import com.metrowin.keyboard.gif.GifRepository
import com.metrowin.keyboard.integration.LauncherLink
import com.metrowin.keyboard.layout.Key
import com.metrowin.keyboard.layout.KeyType
import com.metrowin.keyboard.layout.KeyboardBuilder
import com.metrowin.keyboard.layout.LanguageLayout
import com.metrowin.keyboard.layout.Page
import com.metrowin.keyboard.service.AdaptiveColor
import com.metrowin.keyboard.settings.HelperActivity
import com.metrowin.keyboard.settings.SettingsActivity
import com.metrowin.keyboard.theme.KeyboardColors
import com.metrowin.keyboard.theme.KeyboardTheme
import com.metrowin.keyboard.translate.Providers
import com.metrowin.keyboard.translate.Translator
import com.metrowin.keyboard.tutorial.Tutorial
import com.metrowin.keyboard.ui.ClipboardPanel
import com.metrowin.keyboard.ui.ClipResults
import com.metrowin.keyboard.ui.MiniField
import com.metrowin.keyboard.ui.TranslatePanel
import com.metrowin.keyboard.ui.TutorialPanel
import com.metrowin.keyboard.ui.appear
import com.metrowin.keyboard.ui.EmojiPanel
import com.metrowin.keyboard.ui.EmojiResults
import com.metrowin.keyboard.ui.GifPanel
import com.metrowin.keyboard.ui.Icon
import com.metrowin.keyboard.ui.ImageLoader
import com.metrowin.keyboard.ui.KeyboardListener
import com.metrowin.keyboard.ui.TaskItem
import com.metrowin.keyboard.ui.KeyboardView
import com.metrowin.keyboard.ui.Slot
import com.metrowin.keyboard.ui.SuggestionBar
import com.metrowin.keyboard.ui.Tool
import com.metrowin.keyboard.voice.VoiceCommands
import com.metrowin.keyboard.voice.VoiceInput
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The MetroWin keyboard. This class owns the text logic: what is being typed (the composing word), when a word ends, what is
 * corrected, learned and suggested, and it connects the keys, the bar and the panels to the app being typed in.
 */
open class MetroWinIME : InputMethodService(), KeyboardListener, SuggestionBar.Listener {
    private enum class Field { TEXT, PASSWORD, EMAIL, URI, NUMBER, PHONE, NONE }
    private enum class Panel { NONE, EMOJI, CLIPBOARD, GIF, TRANSLATE, TUTORIAL, EDIT }

    private class Correction(val typed: String, val corrected: String, val delimiter: String)
    private class SwipeResult(val word: String, val inserted: String)

    private lateinit var app: KeyboardApp
    private lateinit var feedback: Feedback
    private lateinit var images: ImageLoader
    private lateinit var gifRepo: GifRepository
    private lateinit var voice: VoiceInput
    private lateinit var translator: Translator
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newSingleThreadExecutor()

    /** Where suggestions and swipes are computed. Tests replace it with one that runs at once. */
    internal var worker: java.util.concurrent.Executor = guarded(pool)

    /** A mistake in one piece of background work loses that answer only, not the whole keyboard. */
    internal fun guarded(inner: java.util.concurrent.Executor) = java.util.concurrent.Executor { task ->
        inner.execute { try { task.run() } catch (e: Exception) { Log.w(TAG, "background work failed", e); com.metrowin.keyboard.ErrorLog.add(applicationContext, e) } }
    }
    private val prefs get() = app.prefs

    // views
    private var root: LinearLayout? = null
    private var bar: SuggestionBar? = null
    private var strip: FrameLayout? = null
    private var frame: FrameLayout? = null
    private var keyboard: KeyboardView? = null
    private var emoji: EmojiPanel? = null
    private var emojiResults: EmojiResults? = null
    private var clipResults: ClipResults? = null
    private var miniField: MiniField? = null
    private class Mini(val kind: String, val buffer: StringBuilder, val item: com.metrowin.keyboard.clipboard.ClipItem? = null)
    private var mini: Mini? = null
    private var clipboardPanel: ClipboardPanel? = null
    private var gifPanel: GifPanel? = null
    private var translatePanel: TranslatePanel? = null
    private var tutorialPanel: TutorialPanel? = null
    private var editPanel: com.metrowin.keyboard.ui.EditPanel? = null
    private var actionRow: com.metrowin.keyboard.ui.ActionRow? = null
    private var hasSelection = false
    private var pkg: String? = null
    private val edit = EditActions({ currentInputConnection }, ::sendCombo)
    private var stickyCtrl = false
    private var stickyAlt = false
    private var repeatCount = 0
    private var clipBadge = false
    private var lastEdit = 0L
    private var navInset = 0
    private var colors: KeyboardColors? = null

    // state
    private var engine: LanguageEngine? = null
    private var page = Page.LETTERS
    private var panel = Panel.NONE
    private var shift = 0
    private var lastShiftTap = 0L
    private var field = Field.NONE
    private var predictionOn = false
    private var learningOn = false
    private var inLauncher = false
    private var gifSearching = false
    private val gifQuery = StringBuilder()
    private var emojiSearching = false
    private val emojiQuery = StringBuilder()
    private val composing = StringBuilder()

    // Where each letter of the word being typed was tapped, for the correction (see Corrector). Kept as a log of the last letters typed
    // that is checked against the word before use, so a word that was not typed key by key (a restored one) simply has no touch data.
    private class Tapped(val ch: Char, val touch: Map<Char, Float>?, val tap: LiveTap? = null)
    private val tapped = ArrayList<Tapped>()
    private var pendingTouch: Map<Char, Float>? = null
    private var pendingTap: LiveTap? = null
    private var prevWord: String? = null
    private var prevWord2: String? = null
    // The words of the text before the cursor (for the language of the text) and the one after it, when typing in the middle.
    private var ctxWords: List<String> = emptyList()
    private var afterWord: String? = null
    private var latest: WordSuggestions? = null
    private var suggestSeq = 0
    private var lastCorrection: Correction? = null
    private var autoSpace = false
    private var lastSwipe: SwipeResult? = null
    private var lastSpaceTime = 0L
    private var bgBitmap: Bitmap? = null
    private var bgStamp = -1L
    private var refreshPending = false

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // What an emoji tap writes (counts, recent, favourites, tones) changes nothing on screen: no full redraw for each tap.
        if (key == K.EMOJI_RECENT || key == K.EMOJI_COUNTS || key == K.EMOJI_FAVORITES || key == "emoji_tones" ||
            key == K.UPDATE_LAST || key == K.UPDATE_RELEASE || key == K.UPDATE_NOTICED) return@OnSharedPreferenceChangeListener
        if (key == K.CUSTOM_BLOCKED) app.reloadEngines()
        scheduleRefresh()
    }
    private val adaptiveListener: () -> Unit = { if (prefs.adaptiveColor) scheduleRefresh() }
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { captureClip(copied = true) }

    private fun screenHeight(): Int =
        if (android.os.Build.VERSION.SDK_INT >= 30) getSystemService(android.view.WindowManager::class.java).currentWindowMetrics.bounds.height()
        else resources.displayMetrics.heightPixels

    internal val keyboardView get() = keyboard
    internal val suggestionBar get() = bar
    internal val shiftState get() = shift

    // --- lifecycle --------------------------------------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        app = KeyboardApp.of(this)
        feedback = Feedback(this, prefs)
        images = ImageLoader(this)
        gifRepo = GifRepository(this, prefs)
        voice = VoiceInput(this, prefs, voiceCallbacks)
        translator = Translator(prefs)
        prefs.sp.registerOnSharedPreferenceChangeListener(prefsListener)
        AdaptiveColor.add(adaptiveListener)
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).addPrimaryClipChangedListener(clipListener)
        // The dictionaries and the emoji list load now, in the background, so the first word typed and the first opening of the emoji do not wait for them.
        val ids = activeLayouts().map { it.id }
        pool.execute { ids.forEach { runCatching { app.engine(it) } } }
        EmojiData.preload(applicationContext)
    }

    override fun onDestroy() {
        prefs.sp.unregisterOnSharedPreferenceChangeListener(prefsListener)
        AdaptiveColor.remove(adaptiveListener)
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).removePrimaryClipChangedListener(clipListener)
        voice.stop()
        app.saveAll()
        feedback.release(); translator.shutdown(); liveTranslator.shutdown(); gifRepo.shutdown(); images.shutdown(); pool.shutdownNow()
        super.onDestroy()
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onCreateInputView(): View {
        val ctx = this
        // Android builds the view again on a change of theme, rotation, font...: the panels of the old one are not in the new one.
        dropPanels()
        gifSearching = false; emojiSearching = false; mini = null
        val kb = KeyboardView(ctx).also { it.listener = this }
        val bar = SuggestionBar(ctx).also { it.listener = this }
        emojiResults = EmojiResults(ctx).also { it.onPick = { e -> emojiListener.onEmoji(e) } }
        clipResults = ClipResults(ctx).also { it.onPick = { item -> clipListener2.onPaste(item); exitMini() } }
        miniField = MiniField(ctx)
        val frame = FrameLayout(ctx).apply { clipChildren = false } // the key preview rises over the bar
        frame.addView(kb, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val strip = FrameLayout(ctx).apply { visibility = View.GONE }
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val actionRow = com.metrowin.keyboard.ui.ActionRow(ctx).also { it.visibility = View.GONE; it.onAction = { id -> if (id == "edit") onTool(Tool.EDIT) else editListener.onAction(id) } }
        root.addView(actionRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.density * 38).toInt()))
        root.addView(strip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.density * 100).toInt()))
        root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // Android 15 draws the keyboard window edge to edge, behind the navigation bar (or behind the launcher's own bar drawn there).
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            // Also the caption bar: with the three buttons in landscape the system reports the strip where it draws its keyboard buttons
            // (the hide arrow and the language globe) there, not as a navigation bar, and it would cover the bottom row of keys.
            navInset = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()).bottom
            insets
        }
        root.viewTreeObserver.addOnGlobalLayoutListener {
            val loc = IntArray(2); root.getLocationOnScreen(loc); AdaptiveColor.keyboardTop = loc[1]
            // Pad only when the window really reaches the bottom edge of the screen, so a phone that already puts it above the bar is not padded twice.
            val reachesBottom = loc[1] + root.height >= screenHeight() - 2
            val wanted = (if (reachesBottom) navInset else 0) + (resources.displayMetrics.density * prefs.bottomPadding).toInt()
            if (root.paddingBottom != wanted) root.setPadding(0, 0, 0, wanted)
        }
        pageSig = ""
        this.root = root; this.bar = bar; this.strip = strip; this.frame = frame; this.keyboard = kb
        this.actionRow = actionRow
        applyAll()
        return root
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        composing.clear(); latest = null; lastCorrection = null; autoSpace = false; lastSwipe = null
        classify(attribute)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        classify(info)
        AdaptiveColor.keyboardShown = true
        stickyCtrl = false; stickyAlt = false; translationUndo = null
        // Also ends a GIF search, which puts its panel back with the others.
        showPanel(Panel.NONE)
        page = if (field == Field.NUMBER || field == Field.PHONE) Page.NUMBERS else Page.LETTERS
        applyAll()
        bar?.closeTools()
        refreshContext()
        updateShiftFromCursor()
        updateSuggestions()
        captureClip(copied = false)
        offerUpdate()
    }

    /** What the last "Replace" of the translation took away and what it put: the bar offers to swap them back. */
    private var translationUndo: Pair<String, String>? = null

    private var updateNotice = false
    private var updateTried = 0L

    /**
     * A new version is found by the check every 12 hours (or here, when it is overdue) and the keyboard has no leave to post notifications:
     * so when it opens, a line on the bar says so for a few seconds, at most once every 6 hours; a tap opens the app (the update tile is at the top).
     */
    private fun offerUpdate() {
        if (field == Field.PASSWORD || panel != Panel.NONE) return
        val now = System.currentTimeMillis()
        if (prefs.updateAuto && now - prefs.updateLast > com.metrowin.keyboard.update.Updates.EVERY_MS && now - updateTried > 60 * 60 * 1000) {
            updateTried = now // a failed check is tried again in an hour, not at every opening
            // A thread of its own: on a bad network the check must not hold up the suggestions and the swipes, which share [pool].
            Thread { runCatching { com.metrowin.keyboard.update.Updates.check(applicationContext) } }.start()
        }
        val r = com.metrowin.keyboard.update.Updates.pending(this) ?: return
        if (now - prefs.updateNoticed < 6L * 60 * 60 * 1000) return
        prefs.updateNoticed = now
        updateNotice = true
        bar?.setStatus(getString(R.string.update_notice, r.version))
        main.postDelayed({ clearUpdateNotice() }, 6000)
    }

    private fun clearUpdateNotice() {
        if (!updateNotice) return
        updateNotice = false
        if (!gifSearching && !emojiSearching && !voice.isActive) bar?.setStatus(null)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        AdaptiveColor.keyboardShown = false
        finishComposingQuietly()
        voice.stop()
        emoji?.dismissPopup()
        // The statistics stay here (they change on this thread); the dictionaries are written in the background.
        app.stats.save()
        worker.execute { app.saveEngines() }
    }

    override fun onFinishInput() {
        super.onFinishInput()
        finishComposingQuietly()
    }

    override fun onCurrentInputMethodSubtypeChanged(subtype: InputMethodSubtype?) {
        super.onCurrentInputMethodSubtypeChanged(subtype)
        val tag = subtype?.languageTag?.takeIf { it.isNotBlank() } ?: return
        val layout = app.layouts.forLanguage(tag)
        if (layout.id != prefs.currentLanguage && app.layouts.get(tag.substringBefore('-').lowercase()) != null) setLanguage(layout)
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        hasSelection = newSelStart != newSelEnd
        updateActionRow()
        // Updates that were sent before our own last edit arrive late: they must not end the word being typed.
        val ours = SystemClock.uptimeMillis() - lastEdit < 250
        if (composing.isNotEmpty() && !ours && (newSelStart != candidatesEnd || newSelEnd != candidatesEnd)) {
            // The cursor left the word being typed: it is a finished word now.
            composing.clear(); currentInputConnection?.finishComposingText(); latest = null
        }
        if (composing.isEmpty()) {
            main.removeCallbacks(contextRefresh)
            main.postDelayed(contextRefresh, 60)
        }
    }

    /** The row of editing buttons: always, never, or only while some text is selected. */
    private fun updateActionRow() {
        val show = panel == Panel.NONE && when (prefs.actionRow) { "on" -> true; "auto" -> hasSelection; else -> false } && field != Field.NONE && field != Field.NUMBER && field != Field.PHONE
        actionRow?.visibility = if (show) View.VISIBLE else View.GONE
    }

    private val contextRefresh = Runnable { refreshContext(); updateSuggestions() }

    private fun finishComposingQuietly() {
        if (composing.isNotEmpty()) { composing.clear(); currentInputConnection?.finishComposingText() }
    }

    // --- field and settings -----------------------------------------------------------------------------------------

    private fun classify(info: EditorInfo?) {
        val t = info?.inputType ?: 0
        val cls = t and InputType.TYPE_MASK_CLASS
        val variation = t and InputType.TYPE_MASK_VARIATION
        field = when (cls) {
            InputType.TYPE_CLASS_NUMBER -> if (variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) Field.PASSWORD else Field.NUMBER
            InputType.TYPE_CLASS_PHONE -> Field.PHONE
            InputType.TYPE_CLASS_DATETIME -> Field.NUMBER
            InputType.TYPE_CLASS_TEXT -> when (variation) {
                InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> Field.PASSWORD
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> Field.EMAIL
                InputType.TYPE_TEXT_VARIATION_URI -> Field.URI
                else -> Field.TEXT
            }
            else -> Field.NONE
        }
        inLauncher = LauncherLink.isLauncher(info?.packageName)
        pkg = info?.packageName
        val noSuggestions = t and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0
        // In the launcher's search box a word is not a sentence: no completion, correction or learning there.
        predictionOn = prefs.suggestions && field == Field.TEXT && !noSuggestions && !inLauncher && !app.rules.bool(pkg, AppRules.NO_SUGGEST)
        val noLearning = (info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0
        learningOn = prefs.learn && field == Field.TEXT && !noLearning && !inLauncher && !privateNow()
    }

    /** Incognito, or an app set to private typing: nothing is learned, kept in the clipboard history or counted. */
    private fun privateNow() = prefs.incognito || app.rules.isPrivate(pkg)

    private fun autocorrectOn() = prefs.autocorrect && !app.rules.bool(pkg, AppRules.NO_AUTOCORRECT)

    private fun numberRowOn(land: Boolean = isLandscape()) = if (prefs.separateLand && land) prefs.numberRowLand else prefs.numberRow

    private fun isLandscape() = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    /** A key with modifiers (Ctrl+Z...), sent as the app would get it from a hardware keyboard. */
    private fun sendCombo(code: Int, meta: Int) {
        val ic = currentInputConnection ?: return
        val now = SystemClock.uptimeMillis()
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta))
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, meta))
    }

    private fun scheduleRefresh() {
        if (refreshPending) return
        refreshPending = true
        main.postDelayed({ refreshPending = false; if (root != null) applyAll() }, 40)
    }

    private fun activeLayouts(): List<LanguageLayout> =
        prefs.languages.mapNotNull { app.layouts.get(it) }.ifEmpty { listOf(app.layouts.forLanguage(Locale.getDefault().language)) }

    private fun currentLayout(): LanguageLayout {
        val active = activeLayouts()
        val saved = prefs.currentLanguage
        return active.firstOrNull { it.id == saved } ?: app.layouts.get(saved ?: "") ?: active.first()
    }

    private fun setLanguage(layout: LanguageLayout) {
        finishWord(autocorrect = false)
        prefs.currentLanguage = layout.id
        engine = null
        loadEngine(layout)
        applyKeyboardPage()
        updateSuggestions()
    }

    private fun loadEngine(layout: LanguageLayout) {
        app.cachedEngine(layout.id)?.let { engine = it; return }
        worker.execute {
            val e = app.engine(layout.id)
            main.post { if (currentLayout().id == layout.id) { engine = e; updateSuggestions() } }
        }
    }

    private fun options() = SuggestOptions(
        autocorrect = autocorrectOn(), nextWord = prefs.nextWord, phrases = prefs.phrases,
        blockOffensive = prefs.blockOffensive, usePersonal = learningOn || prefs.learn, smart = prefs.smartCorrect,
    )

    private fun backgroundBitmap(): Bitmap? {
        if (!prefs.imageBackground) return null
        val f = File(filesDir, "background.jpg")
        if (!f.exists()) return null
        if (f.lastModified() == bgStamp && bgBitmap != null) return bgBitmap
        bgStamp = f.lastModified()
        bgBitmap = runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
        return bgBitmap
    }

    /** Applies every setting to the views. Cheap enough to run on any change. */
    private fun applyAll() {
        val kb = keyboard ?: return
        val picture = if (prefs.usePictureAccent && prefs.imageBackground) prefs.pictureAccent else 0
        val c = KeyboardTheme.resolve(this, prefs, KeyboardTheme.isSystemDark(this), if (prefs.adaptiveColor) AdaptiveColor.color else null, picture)
        colors = c
        kb.setColors(c); bar?.setColors(c); emoji?.setColors(c); emojiResults?.setColors(c); clipResults?.setColors(c); miniField?.setColors(c); clipboardPanel?.setColors(c); gifPanel?.setColors(c); translatePanel?.setColors(c); tutorialPanel?.setColors(c)
        root?.setBackgroundColor(c.background)
        kb.setBackgroundImage(backgroundBitmap(), prefs.imageDim)
        val land = isLandscape()
        val sep = prefs.separateLand && land
        // One hand: the keys shrink to one side of the screen. A height set for this app wins over the general one.
        var width = if (sep) prefs.keyboardWidthLand else prefs.keyboardWidth
        var align = prefs.keyboardAlign
        if (prefs.oneHand != "off") { width = minOf(width, 78); align = prefs.oneHand }
        val height = app.rules.int(pkg, AppRules.HEIGHT).takeIf { it > 0 } ?: if (land) prefs.keyHeightLand else prefs.keyHeight
        kb.setMetrics(height, if (sep) prefs.keyGapLand else prefs.keyGap, width, align)
        val wide = resources.configuration.screenWidthDp >= 600
        kb.setExtras(prefs.split == "on" || (prefs.split == "auto" && land && wide), prefs.keyTextScale, prefs.touchMinMs, prefs.previewDigits, prefs.highContrast)
        bar?.setBarHeight(when (prefs.barSize) { "small" -> 38f; "large" -> 54f; else -> 46f })
        editPanel?.setColors(c)
        actionRow?.setColors(c); updateActionRow()
        kb.setWantTouch(predictionOn && prefs.smartCorrect)
        kb.setWantLive(prefs.calibLive && prefs.calibOn)
        applyTouchModel(kb, land); kb.setHoldSymbolsEmoji(prefs.symbolsHoldEmoji); kb.setSpaceTask(spaceTaskItems()); bar?.setMenuButton(!prefs.spaceTask)
        kb.setBehavior(prefs.longPressSymbols, prefs.longPressMs, prefs.swipe && field == Field.TEXT, prefs.spaceCursor, prefs.keyHints, prefs.keyPreview)
        bar?.setQuickTool(Tool.from(prefs.quickTool)); bar?.setBadge(clipBadge && Tool.from(prefs.quickTool) == Tool.CLIPBOARD)
        clipboardPanel?.setImagesEnabled(prefs.clipboardImages)
        feedback.prepare()
        val layout = currentLayout()
        if (engine?.layout?.id != layout.id) { engine = null; loadEngine(layout) }
        applyKeyboardPage()
        // Options that were switched off while the bar showed something.
        if (!prefs.suggestions) bar?.setSlots(listOf(null, null, null))
    }

    private var pageSig = ""

    private fun applyKeyboardPage() {
        val kb = keyboard ?: return
        val layout = currentLayout()
        val several = activeLayouts().size > 1
        // The globe can be hidden to give the space bar its room; then holding the space bar changes language.
        // shouldOfferSwitchingToNextInputMethod is from Android 9; on 8.x only our own languages can be switched.
        val multi = (several || (Build.VERSION.SDK_INT >= 28 && shouldOfferSwitchingToNextInputMethod())) && prefs.languageKey
        val variant = when (field) { Field.EMAIL -> "email"; Field.URI -> "url"; else -> "text" }
        // The keys are built again only when something that shapes them changed (every setting change comes through here).
        val sig = "$page|${layout.hashCode()}|${numberRowOn()}|${prefs.keyHints}|$multi|${prefs.emojiKey}|${prefs.arrangement}|$variant|${prefs.bottomSwap}|${field == Field.PHONE}"
        if (sig != pageSig) {
            pageSig = sig
            kb.setPage(when (page) {
                Page.LETTERS -> KeyboardBuilder.letters(layout, numberRowOn(), prefs.keyHints, multi, prefs.emojiKey, prefs.arrangement, variant, prefs.bottomSwap)
                Page.SYMBOLS_1, Page.SYMBOLS_2, Page.SYMBOLS_3 -> KeyboardBuilder.symbols(page, numberRowOn(), layout, prefs.emojiKey)
                Page.NUMBERS -> KeyboardBuilder.numbers(field == Field.PHONE)
            })
        }
        kb.setLanguageName(if (privateNow()) layout.name + " · " + getString(R.string.incognito_short) else layout.name)
        kb.setSpaceLanguageSwitch(several && !prefs.languageKey)
        kb.setShift(shift)
        val action = currentInputEditorInfo?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        val noAction = currentInputEditorInfo?.imeOptions?.and(EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        kb.setEnterAction(
            if (noAction) Icon.ENTER else when (action) {
                EditorInfo.IME_ACTION_SEARCH -> Icon.SEARCH
                EditorInfo.IME_ACTION_SEND -> Icon.SEND
                EditorInfo.IME_ACTION_GO, EditorInfo.IME_ACTION_NEXT -> Icon.ARROW_RIGHT
                EditorInfo.IME_ACTION_DONE -> Icon.CHECK
                else -> Icon.ENTER
            }, null,
        )
    }

    // --- text context -----------------------------------------------------------------------------------------------

    /** Reads the two words before the cursor (not the one being typed), for the next-word prediction. */
    private var ctxBefore: CharSequence? = null
    private var ctxAfter: CharSequence? = null
    private var ctxAt = 0L

    /** The text read by [refreshContext], for the calls that follow it in the same step; a read of its own when it is out of date. */
    private fun ctxValid() = ctxBefore != null && ctxAfter != null && ctxAt >= lastEdit && SystemClock.uptimeMillis() - ctxAt < 50
    private fun textBefore(n: Int): CharSequence? = if (ctxValid()) ctxBefore!!.let { it.subSequence(maxOf(0, it.length - n), it.length) } else currentInputConnection?.getTextBeforeCursor(n, 0)
    private fun textAfter(n: Int): CharSequence? = if (ctxValid()) ctxAfter!!.let { it.subSequence(0, minOf(n, it.length)) } else currentInputConnection?.getTextAfterCursor(n, 0)

    private fun refreshContext() {
        val ic = currentInputConnection ?: return
        ctxBefore = null
        if (field != Field.TEXT) { prevWord = null; prevWord2 = null; ctxWords = emptyList(); afterWord = null; return }
        val before = ic.getTextBeforeCursor(240, 0) ?: return
        val afterText = ic.getTextAfterCursor(40, 0)
        ctxBefore = before; ctxAfter = afterText ?: ""; ctxAt = SystemClock.uptimeMillis()
        val join = currentLayout().joinApostrophe
        val text = if (composing.isNotEmpty() && before.length >= composing.length) before.subSequence(0, before.length - composing.length) else before
        // A word right against the cursor and not being typed is not a context (the user tapped in the middle of text).
        val words = if (composing.isEmpty() && text.isNotEmpty() && text.last() != ' ' && text.last() != '\n') emptyList() else Text.previousWords(text, join, 2)
        prevWord = words.getOrNull(0); prevWord2 = words.getOrNull(1)
        ctxWords = Polyglot.recentWords(text)
        // The next word counts only when the cursor sits before a space and a word; against a word it would be the rest of the same one.
        afterWord = afterText?.let { a -> a.trimStart().takeIf { a.isNotEmpty() && a[0].isWhitespace() && it.firstOrNull()?.isLetter() == true } }
            ?.let { Regex("\\p{L}+").find(it)?.value?.lowercase() }
    }

    /** The engines of the active languages that are loaded, the keyboard's own first; just the current one when the languages are not mixed. */
    private fun cachedEngines(): List<LanguageEngine> {
        val home = currentLayout().id
        val ids = if (prefs.multiLanguage) (listOf(home) + activeLayouts().map { it.id }.filter { it != home }).take(4) else listOf(home)
        return ids.mapNotNull { app.cachedEngine(it) }
    }

    private fun updateShiftFromCursor() {
        if (!prefs.autoCaps || field != Field.TEXT || inLauncher || page != Page.LETTERS || shift == 2) return
        val info = currentInputEditorInfo ?: return
        val caps = currentInputConnection?.getCursorCapsMode(info.inputType) ?: 0
        setShift(if (caps != 0) 1 else 0)
    }

    private fun setShift(state: Int) { shift = state; keyboard?.setShift(state) }

    // --- keys -------------------------------------------------------------------------------------------------------

    override fun onPress(key: Key) {
        endVoiceText()
        if (voicePaused) { voicePaused = false; bar?.setStatus(null) }
        feedback.press(key.type)
    }

    override fun onTouch(likelihood: Map<Char, Float>) { pendingTouch = likelihood }

    override fun onTap(tap: LiveTap) {
        if (!liveOn()) return
        pendingTap = tap
        liveModel()?.let { m -> if (m.noteKey()) { keyboard?.let { applyTouchModel(it, isLandscape()) }; saveLive(m) } }
    }

    override fun onText(key: Key, text: String) {
        lastSwipe = null
        if (!privateNow()) app.stats.key(if (text.length == 1 && text[0].isLetter()) text.lowercase() else null)
        typeText(text)
    }

    override fun onPopupText(text: String) {
        lastSwipe = null
        typeText(text)
    }

    override fun onShiftLongPress() { setShift(if (shift == 2) 0 else 2) }

    override fun onFunction(key: Key, repeat: Boolean) {
        when (key.type) {
            KeyType.SHIFT -> {
                val now = SystemClock.uptimeMillis()
                setShift(when { shift == 2 -> 0; shift == 1 && now - lastShiftTap < 350 -> 2; shift == 1 -> 0; else -> 1 })
                lastShiftTap = now
            }
            KeyType.BACKSPACE -> { lastSwipe = null; backspace(repeat) }
            KeyType.ENTER -> { lastSwipe = null; enter() }
            KeyType.SPACE -> { lastSwipe = null; space() }
            KeyType.SYMBOLS -> { finishWord(false); page = if (page == Page.LETTERS) Page.SYMBOLS_1 else Page.LETTERS; applyKeyboardPage() }
            KeyType.SYMBOLS_PAGE -> { page = when (page) { Page.SYMBOLS_1 -> Page.SYMBOLS_2; Page.SYMBOLS_2 -> Page.SYMBOLS_3; else -> Page.SYMBOLS_1 }; applyKeyboardPage() }
            KeyType.EMOJI -> { finishWord(false); showPanel(Panel.EMOJI) }
            KeyType.LANGUAGE -> switchLanguage()
            KeyType.CHAR -> typeText(key.label)
        }
    }

    private fun switchLanguage() {
        val all = activeLayouts()
        if (all.size <= 1) { if (Build.VERSION.SDK_INT >= 28) switchToNextInputMethod(false); return }
        val i = all.indexOfFirst { it.id == currentLayout().id }
        setLanguage(all[(i + 1) % all.size])
    }

    override fun onCursorMove(steps: Int) = onCursorMoveMode(steps, select = false, word = false)

    override fun onCursorMoveMode(steps: Int, select: Boolean, word: Boolean) {
        finishWord(false)
        if (word) { repeat(kotlin.math.abs(steps)) { edit.moveWord(if (steps > 0) 1 else -1, select) }; return }
        val code = if (steps > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        repeat(kotlin.math.abs(steps)) { if (select) sendCombo(code, KeyEvent.META_SHIFT_ON) else sendDownUpKeyEvents(code) }
    }

    override fun onLanguageLongPress() { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker() }

    override fun onBackspaceSlide(words: Int) {
        finishWord(false)
        if (words < 0) edit.deleteToLineStart() else repeat(words) { edit.deleteWord() }
        lastCorrection = null
        main.postDelayed({ refreshContext(); updateSuggestions() }, 30)
    }

    // --- typing -----------------------------------------------------------------------------------------------------

    private fun typeText(text: String) {
        try { typeTextNow(text) } finally { pendingTouch = null; pendingTap = null }
    }

    private fun typeTextNow(text: String) {
        lastEdit = SystemClock.uptimeMillis()
        clearUpdateNotice()
        // Another key after an automatic correction: the user did not take it back, so its letters are labelled for live calibration.
        commitLiveHold()
        if (gifSearching) { typeIntoGifSearch(text); return }
        if (emojiSearching) { typeIntoEmojiSearch(text); return }
        if (mini != null) { miniType(text); return }
        val ic = currentInputConnection ?: return
        // Ctrl or Alt held from the Edit panel: the next letter goes as a shortcut (Ctrl+C...), then the modifier lets go.
        if ((stickyCtrl || stickyAlt) && text.length == 1 && text[0].isLetterOrDigit()) {
            finishWord(false)
            val meta = (if (stickyCtrl) KeyEvent.META_CTRL_ON else 0) or (if (stickyAlt) KeyEvent.META_ALT_ON else 0)
            sendCombo(KeyEvent.keyCodeFromString("KEYCODE_" + text.uppercase()), meta)
            stickyCtrl = false; stickyAlt = false; editPanel?.refresh()
            return
        }
        lastCorrection = null; translationUndo = null
        // A bracket or a quote typed over a selection goes around it instead of replacing it.
        CLOSERS[text]?.let { close ->
            val selected = ic.getSelectedText(0)
            if (!selected.isNullOrEmpty()) {
                // A word still being composed would take the text instead of the selection: it is closed where it is.
                composing.setLength(0); latest = null; ic.finishComposingText()
                ic.commitText(text + selected + close, 1)
                autoSpace = false; refreshContext(); updateSuggestions()
                return
            }
        }
        val layout = currentLayout()
        val isWord = predictionOn && page == Page.LETTERS &&
            (text.all { Text.isWordChar(it) } || (text.length == 1 && Text.isApostrophe(text[0]) && layout.joinApostrophe && composing.isNotEmpty()))
        if (isWord) {
            relabelRetyped(text)
            for ((i, ch) in text.withIndex()) tapped += Tapped(ch.lowercaseChar(), if (i == 0) pendingTouch else null, if (i == 0) pendingTap else null)
            if (tapped.size > 64) tapped.subList(0, 32).clear()
            composing.append(text)
            ic.setComposingText(composing, 1)
            autoSpace = false
            if (shift == 1) setShift(0)
            updateSuggestions()
        } else {
            val apostropheBreak = text.length == 1 && Text.isApostrophe(text[0])
            finishWord(autocorrect = !apostropheBreak, delimiter = text)
            if (autoSpace && text.length == 1 && text[0] in ".,!?;:)]}") ic.deleteSurroundingText(1, 0)
            autoSpace = false
            ic.commitText(text, 1)
            if (shift == 1) setShift(0)
            if (text.length == 1 && text[0] in ".!?") updateShiftSoon()
            refreshContext(); updateSuggestions()
        }
    }

    private val shiftRun = Runnable { updateShiftFromCursor() }
    private fun updateShiftSoon() { main.removeCallbacks(shiftRun); main.postDelayed(shiftRun, 30) }

    private fun space() {
        lastEdit = SystemClock.uptimeMillis()
        clearUpdateNotice()
        if (gifSearching) { typeIntoGifSearch(" "); return }
        if (emojiSearching) { typeIntoEmojiSearch(" "); return }
        if (mini != null) { miniType(" "); return }
        val ic = currentInputConnection ?: return
        val now = SystemClock.uptimeMillis()
        if (composing.isNotEmpty()) {
            finishWord(autocorrect = true, delimiter = " ")
            ic.commitText(" ", 1)
            lastSpaceTime = now
        } else {
            val before = ic.getTextBeforeCursor(3, 0)
            if (prefs.doubleSpace && field == Field.TEXT && now - lastSpaceTime < 600 && before != null && before.length >= 2 &&
                before.last() == ' ' && before[before.length - 2].let { it.isLetterOrDigit() || it == ')' || it == '"' }
            ) {
                ic.deleteSurroundingText(1, 0)
                ic.commitText(prefs.doubleSpaceChar + " ", 1)
                lastSpaceTime = 0
            } else {
                ic.commitText(" ", 1)
                lastSpaceTime = now
            }
        }
        autoSpace = false
        refreshContext(); updateShiftFromCursor(); updateSuggestions(); capsAfterMarks(); scheduleLive()
    }

    /** After a space that follows one of the marks the user chose (a colon, say), the next letter is a capital. */
    private fun capsAfterMarks() {
        if (!prefs.autoCaps || field != Field.TEXT || page != Page.LETTERS || shift == 2 || inLauncher) return
        val b = currentInputConnection?.getTextBeforeCursor(2, 0) ?: return
        if (b.length == 2 && b[1] == ' ' && b[0] in prefs.autoCapsMarks) setShift(1)
    }

    private fun enter() {
        lastEdit = SystemClock.uptimeMillis()
        if (gifSearching) { gifPanel?.run(gifQuery.toString().ifBlank { null }); exitGifSearch(); return }
        if (emojiSearching) { showPanel(Panel.EMOJI); return }
        if (mini != null) { miniEnter(); return }
        val ic = currentInputConnection ?: return
        finishWord(autocorrect = true, delimiter = "\n")
        val info = currentInputEditorInfo
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val noAction = (info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
        if (!noAction && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) ic.performEditorAction(action)
        else sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        autoSpace = false
        refreshContext(); updateShiftFromCursor(); updateSuggestions()
    }

    private fun backspace(repeat: Boolean) {
        lastEdit = SystemClock.uptimeMillis()
        repeatCount = if (repeat) repeatCount + 1 else 0
        if (gifSearching) { if (gifQuery.isNotEmpty()) gifQuery.deleteCharAt(gifQuery.length - 1); showGifQuery(); return }
        if (emojiSearching) {
            if (emojiQuery.isEmpty()) showPanel(Panel.EMOJI) else { emojiQuery.deleteCharAt(emojiQuery.length - 1); showEmojiQuery() }
            return
        }
        if (mini != null) { miniBackspace(); return }
        val ic = currentInputConnection ?: return
        if (composing.isNotEmpty()) {
            composing.setLength(composing.length - 1)
            val gone = tapped.removeLastOrNull()
            lastGone = if (liveOn()) gone else null
            if (gone != null && liveOn()) liveModel()?.noteDelete()
            goneAt = SystemClock.uptimeMillis()
            if (composing.isEmpty()) ic.commitText("", 1) else ic.setComposingText(composing, 1)
            updateSuggestions()
            return
        }
        val lc = lastCorrection
        if (!repeat && lc != null) {
            // The first backspace after an automatic correction gives back what the user typed.
            val expected = lc.corrected + lc.delimiter
            val before = ic.getTextBeforeCursor(expected.length, 0)?.toString()
            if (before == expected) {
                ic.beginBatchEdit()
                ic.deleteSurroundingText(expected.length, 0)
                composing.append(lc.typed)
                ic.setComposingText(composing, 1)
                ic.endBatchEdit()
                if (!privateNow()) app.stats.undone()
                lastCorrection = null
                liveHold = null      // the correction was wrong, so what it said about the taps is not used
                if (learningOn) {
                    engine?.user?.learn(null, lc.typed.lowercase())
                    for (e in cachedEngines().ifEmpty { listOfNotNull(engine) }) e.user.reject(lc.typed.lowercase(), lc.corrected.lowercase())
                }
                updateSuggestions()
                return
            }
        }
        lastCorrection = null
        autoSpace = false
        // Held long enough, backspace goes on by whole words.
        if (repeat && repeatCount > 14 && edit.deleteWord()) { afterDeleteSoon(true); updateShiftSoon(); return }
        edit.noteBackspace()
        if (!privateNow()) app.stats.deleted()
        sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        afterDeleteSoon(repeat)
        updateShiftSoon()
    }

    private val afterDelete = Runnable { refreshContext(); updateSuggestions() }

    /** The context and the suggestions are worked out once, after the deleting stops (a held key deletes ten times a second). */
    private fun afterDeleteSoon(repeating: Boolean) { main.removeCallbacks(afterDelete); main.postDelayed(afterDelete, if (repeating) 160L else 30L) }

    // --- words ------------------------------------------------------------------------------------------------------

    /** Ends the word being typed: applies the automatic correction if wanted, learns it, and commits it. */
    private fun finishWord(autocorrect: Boolean, delimiter: String = "") {
        if (composing.isEmpty()) return
        val ic = currentInputConnection
        val typed = composing.toString()
        var final = typed
        var expanded = false
        // A text shortcut ("addr" -> the address) wins over every correction, and backspace takes it back like one.
        val snippet = if (autocorrect && field == Field.TEXT) snippets().expand(typed, currentLayout().locale, ::clipText) else null
        if (snippet != null) { final = snippet; expanded = true }
        else {
            var s = latest
            if (autocorrect && autocorrectOn() && predictionOn && (s == null || s.typed != typed)) {
                // The answer for this word is still being worked out: wait a moment for it (40 ms at most) rather than lose the correction.
                computeLatch?.await(40, java.util.concurrent.TimeUnit.MILLISECONDS)
                s = computed?.takeIf { it.typed == typed }
            }
            if (autocorrect && autocorrectOn() && predictionOn && s != null && s.typed == typed && s.autocorrect != null) final = s.autocorrect
            // A name or an acronym typed in small letters gets the capitals it had when it was written right.
            else if (autocorrect && autocorrectOn() && predictionOn && typed == typed.lowercase()) proper.get(typed)?.let { final = it }
        }
        val mid = learningOn && typed[0].isUpperCase() && midSentence(typed.length)
        liveLabelWord(typed, final, expanded)
        composing.setLength(0)
        ic?.commitText(final, 1)
        lastCorrection = if (final != typed) Correction(typed, final, delimiter) else null
        if (!expanded) { learn(final); if (learningOn) proper.note(typed, mid) }
        if (!privateNow()) { app.stats.word(); if (final != typed && !expanded) app.stats.corrected() }
        latest = null
    }

    // --- live calibration -------------------------------------------------------------------------------------------
    // The keyboard keeps calibrating while the user types (see LiveCalibrator): every letter tap is a sample once it is known which key
    // was meant. A word left alone (and known) means every letter hit its key; a letter deleted and retyped as a neighbouring key was
    // meant for that key; a letter the automatic correction changed, and the user did not take back, was meant for the corrected letter.

    private class Label(val tap: LiveTap, val meant: Char, val mx: Float, val my: Float, val weight: Double)
    private var live: LiveCalibrator? = null
    private var liveHold: List<Label>? = null          // labels of a corrected word, waiting to see whether the user takes the correction back
    private var lastGone: Tapped? = null               // the letter just deleted from the word being typed
    private var goneAt = 0L

    /** How many labelled taps the live model has taken in (for the tests). */
    internal val liveSamples get() = live?.samples ?: 0

    private fun liveOn() = prefs.calibLive && prefs.calibOn && field == Field.TEXT && !privateNow() && Calibrator.current == null

    /** What makes one keyboard geometry different from another for the correction: the size and place of the keys on the screen. */
    private fun liveSignature(land: Boolean) = listOf(
        land, if (land) prefs.keyHeightLand else prefs.keyHeight, app.rules.int(pkg, AppRules.HEIGHT), if (land) prefs.keyGapLand else prefs.keyGap,
        if (land) prefs.keyboardWidthLand else prefs.keyboardWidth, prefs.split, prefs.oneHand, if (land) prefs.numberRowLand else prefs.numberRow, prefs.separateLand,
    ).joinToString("|")

    /** The model for the keyboard as it is now: the one in memory, else the saved one, else a new one that starts from the saved calibration. */
    private fun liveModel(): LiveCalibrator? {
        val land = isLandscape()
        val sig = liveSignature(land)
        val base = prefs.calibBias(land)
        live?.let { if (it.geometry == sig && it.baseKey == Bias.encode(base)) return it }
        val saved = LiveCalibrator.decode(prefs.string(if (land) K.CALIB_LIVE_LAND else K.CALIB_LIVE), base, sig)
        return (saved ?: LiveCalibrator(base, sig)).also { live = it }
    }

    private fun liveAdd(l: Label) {
        val m = liveModel() ?: return
        if (m.add(l.tap, l.meant, l.mx, l.my, l.weight)) {
            keyboard?.let { applyTouchModel(it, isLandscape()) }
            saveLive(m)
        }
    }

    private fun saveLive(m: LiveCalibrator) = prefs.putString(if (isLandscape()) K.CALIB_LIVE_LAND else K.CALIB_LIVE, m.encode())

    /** Gives the keyboard the touch correction, key areas and spread to use: the live model's when it is on, else the saved calibration. */
    private fun applyTouchModel(kb: KeyboardView, land: Boolean) {
        val m = if (prefs.calibLive && prefs.calibOn) liveModel() else null
        kb.setBias(m?.bias ?: prefs.calibBias(land))
        kb.setKeyAdjust(m?.keyAdjust())
        kb.setTouchSigma(m?.sigma(prefs.calibSigma) ?: prefs.calibSigma)
    }

    private fun commitLiveHold() { liveHold?.let { h -> liveHold = null; h.forEach(::liveAdd) } }

    private fun farFromTap(t: LiveTap, x: Float, y: Float) = Math.hypot(((x - t.hitX) / t.refW).toDouble(), ((y - t.hitY) / t.refH).toDouble()) > 1.5

    /** A letter was deleted and the next one typed is another key near it: the finger meant that key. */
    private fun relabelRetyped(text: String) {
        val gone = lastGone; lastGone = null
        val tap = gone?.tap ?: return
        if (text.length != 1 || SystemClock.uptimeMillis() - goneAt > 1500 || !liveOn()) return
        val c = text[0].lowercaseChar()
        if (c == gone.ch) return
        val at = keyboard?.letterCenters()?.get(c) ?: return
        if (!farFromTap(tap, at.x, at.y)) liveAdd(Label(tap, c, at.x, at.y, 0.7))
    }

    /** The word is finished: its letters become samples. [final] is what was committed ([typed] unless the correction changed it). */
    private fun liveLabelWord(typed: String, final: String, expanded: Boolean) {
        if (expanded || !liveOn() || typed.isEmpty()) return
        val tail = tapped.takeLast(typed.length)
        if (tail.size != typed.length || tail.indices.any { tail[it].ch != typed[it].lowercaseChar() }) return
        if (final.equals(typed, ignoreCase = true)) {
            // Left alone: its letters hit their keys, if it is a word (a typo left in is not a label).
            val s = (latest ?: computed)?.takeIf { it.typed == typed }
            if (s?.typedIsKnown != true) return
            for (t in tail) t.tap?.let { liveAdd(Label(it, it.hit, it.hitX, it.hitY, 0.5)) }
            return
        }
        if (final.length != typed.length) return
        val centres = keyboard?.letterCenters() ?: return
        val labels = ArrayList<Label>()
        var changed = 0
        for (i in typed.indices) {
            val t = tail[i].tap ?: continue
            val meant = Text.fold(final[i].toString()).firstOrNull() ?: final[i].lowercaseChar()
            if (meant == tail[i].ch) { labels += Label(t, t.hit, t.hitX, t.hitY, 0.5); continue }
            val at = centres[meant] ?: return
            if (farFromTap(t, at.x, at.y)) return
            changed++; labels += Label(t, meant, at.x, at.y, 0.5)
        }
        // A word that is mostly different was not a slip of the finger: no labels from it.
        if (changed in 1..2) liveHold = labels
    }

    /** Whether the word of [len] letters just typed follows other text in its sentence (so a capital on it is part of the word). */
    private fun midSentence(len: Int): Boolean {
        val before = currentInputConnection?.getTextBeforeCursor(len + 4, 0) ?: return false
        val rest = before.dropLast(len).trimEnd(' ')
        return rest.isNotEmpty() && rest.last() !in ".!?\n:"
    }

    private var snippetRaw = ""
    private var snippetSet = com.metrowin.keyboard.engine.Snippets("")
    private fun snippets(): com.metrowin.keyboard.engine.Snippets {
        val raw = prefs.snippets
        if (raw != snippetRaw) { snippetRaw = raw; snippetSet = com.metrowin.keyboard.engine.Snippets(raw) }
        return snippetSet
    }
    private val proper by lazy { com.metrowin.keyboard.engine.ProperWords({ prefs.properWords }, { prefs.properWords = it }) }
    private fun clipText(): String? = app.clipboard.all().firstOrNull { !it.image }?.text

    private fun learn(word: String) {
        val w = word.lowercase()
        if (learningOn && w.length >= 2 && w.none { it.isDigit() }) {
            // The word is learned by the language it belongs to, which is not always the one of the keys.
            val target = Polyglot(cachedEngines().ifEmpty { listOfNotNull(engine) }).learnTarget(w, ctxWords)
            if (target != null && !target.blocklist.contains(w)) target.user.learn(prevWord2, prevWord ?: com.metrowin.keyboard.engine.NextWordSeed.START, w)
        }
        prevWord2 = prevWord; prevWord = w
    }

    private fun capitalise(w: String) = if (shift != 0) w.replaceFirstChar { it.titlecase(currentLayout().locale) } else w

    private fun updateSuggestions() {
        val b = bar ?: return
        val eng = engine
        if (gifSearching || emojiSearching) return
        // A panel (GIFs, clipboard, translation...) has the place of the keys: the bar must not go on offering the words of what was
        // just typed above it, as if the keys were still there.
        if (panel != Panel.NONE) { latest = null; suggestSeq++; b.setSlots(listOf(null, null, null)); return }
        translationUndo?.let { (_, put) ->
            // Offered only while the translation is still what stands before the cursor.
            if (composing.isEmpty() && textBefore(put.length)?.toString() == put) { suggestSeq++; latest = null; b.setSlots(listOf(null, Slot(getString(R.string.tr_undo), undo = true), null)); return }
        }
        // "@ma": names from the contacts, when the user turned that on and allowed it.
        contactToken()?.let { token -> queryContacts(token, ++suggestSeq); return }
        // ":dog": the emoji for the word after a colon take the bar (the colon itself is already in the text, the word is being composed).
        val wanted = emojiWanted()
        if (wanted != null) {
            suggestSeq++
            val found = EmojiData.drawable(emojiSearch(wanted, 40))
            if (found.isNotEmpty()) { latest = null; b.setSlots(found.map { Slot(it, emoji = true) }); return }
        }
        if (eng == null || !predictionOn) { b.setSlots(listOf(null, null, null)); return }
        val typed = composing.toString()
        val seq = ++suggestSeq
        val opts = options()
        val p1 = prevWord; val p2 = prevWord2
        val touch = touchOf(typed)
        val ctx = ctxWords; val after = afterWord
        val home = currentLayout().id
        val ids = if (prefs.multiLanguage) (listOf(home) + activeLayouts().map { it.id }.filter { it != home }).take(4) else listOf(home)
        // A word already written that the cursor is in or at the end of: the bar offers its replacements, as for a word being typed.
        val around = if (typed.isEmpty()) wordAroundCursor() else null
        // finishWord may need this answer before the worker is done: it waits for the latch a moment.
        val latch = if (typed.isNotEmpty()) java.util.concurrent.CountDownLatch(1).also { computeLatch = it; computed = null } else null
        worker.execute {
          try {
            if (seq != suggestSeq) return@execute
            // All the active languages together (loading one that is not loaded yet takes a moment, here, off the main thread).
            val poly = Polyglot(ids.mapNotNull { id -> if (id == eng.layout.id) eng else runCatching { app.engine(id) }.getOrNull() }.ifEmpty { listOf(eng) })
            if (typed.isNotEmpty()) {
                val r = poly.forTyped(typed, p1, p2, after, opts, touch, ctx)
                computed = r
                main.post { if (seq == suggestSeq) { latest = r; showWordSlots(r) } }
            } else {
                val re = around?.let { poly.forTyped(it.first, null, null, null, opts, null, ctx) }
                val alt = re?.candidates?.filter { !it.equals(around.first, true) }?.take(3).orEmpty()
                if (re != null && alt.isNotEmpty()) {
                    main.post { if (seq == suggestSeq) { latest = null; showReplacements(around.first, alt, re.autocorrect) } }
                } else {
                    val next = poly.nextWords(p1, p2, 3, opts, ctx)
                    val phrase = poly.phrase(p1, opts, ctx)
                    main.post { if (seq == suggestSeq) { latest = null; showNextSlots(next, phrase) } }
                }
            }
          } finally { latch?.countDown() }
        }
    }

    @Volatile private var computed: WordSuggestions? = null
    private var computeLatch: java.util.concurrent.CountDownLatch? = null

    /** The taps of the letters of [typed], if the word was typed key by key; null otherwise. */
    private fun touchOf(typed: String): List<Map<Char, Float>?>? {
        val n = typed.length
        if (n == 0 || tapped.size < n) return null
        val tail = tapped.subList(tapped.size - n, tapped.size)
        if (tail.indices.any { tail[it].ch != typed[it].lowercaseChar() }) return null
        return tail.map { it.touch }
    }

    private fun showWordSlots(r: WordSuggestions) {
        val others = r.candidates.filter { it != r.autocorrect && !it.equals(r.typed, true) }
        val slots: List<Slot?> = if (r.autocorrect != null) {
            listOf(Slot(r.typed, literal = true), Slot(r.autocorrect, best = true), others.getOrNull(0)?.let { Slot(it) })
        } else {
            listOf(others.getOrNull(0)?.let { Slot(it) }, Slot(r.typed, literal = !r.typedIsKnown, best = r.typedIsKnown), others.getOrNull(1)?.let { Slot(it) })
        }
        // A shortcut of the user's, or "date" / "time", offers its text in the first place.
        val locale = currentLayout().locale
        val special = snippets().expand(r.typed, locale, ::clipText) ?: Snippets.dateOrTime(r.typed, locale)
        bar?.setSlots(if (special != null) listOf(Slot(special, phrase = true), slots[1], slots[2]) else slots)
    }

    /** Alternatives for a word that is already in the text. The first is the one the engine would have chosen. */
    /** The letters typed after an @ that starts a word, when contact names are wanted and allowed; null otherwise. */
    private fun contactToken(): String? {
        if (!prefs.contactsSuggest || field != Field.TEXT || privateNow() || !predictionOn) return null
        if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return null
        val before = textBefore(25) ?: return null
        return Regex("(?:^|\\s)@(\\p{L}{1,20})\$").find(before)?.groupValues?.get(1)
    }

    private fun queryContacts(token: String, seqNow: Int) {
        worker.execute {
            val names = runCatching {
                val like = token + "%"
                contentResolver.query(
                    android.provider.ContactsContract.Contacts.CONTENT_URI, arrayOf(android.provider.ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                    android.provider.ContactsContract.Contacts.DISPLAY_NAME_PRIMARY + " LIKE ? OR " + android.provider.ContactsContract.Contacts.DISPLAY_NAME_PRIMARY + " LIKE ?", arrayOf(like, "% " + like),
                    android.provider.ContactsContract.Contacts.TIMES_CONTACTED + " DESC",
                )?.use { c -> generateSequence { if (c.moveToNext()) c.getString(0) else null }.take(12).toList() }.orEmpty()
            }.getOrDefault(emptyList()).map { it.substringBefore(' ') }.distinct().take(3)
            main.post { if (seqNow == suggestSeq) { latest = null; val s = names.map { Slot(it, contact = true, replaces = "@" + token) }; bar?.setSlots(listOf(s.getOrNull(1), s.getOrNull(0), s.getOrNull(2))) } }
        }
    }

    private fun showReplacements(word: String, alt: List<String>, best: String?) {
        val c = alt.map { Slot(Text.matchCase(word, it, currentLayout().locale), best = it == best, replaces = word) }
        bar?.setSlots(listOf(c.getOrNull(1), c.getOrNull(0), c.getOrNull(2)))
    }

    private fun showNextSlots(next: List<String>, phrase: String?) {
        val n = next.map { capitalise(it) }
        val lc = lastCorrection
        // Left: take the correction back, or the code that was just copied. Right: the emoji of the word just written, if it has one.
        val left = when {
            lc != null -> Slot(lc.typed, undo = true)
            else -> recentCode()?.let { Slot(it, otp = true) } ?: n.getOrNull(1)?.let { Slot(it) }
        }
        val right = phrase?.let { Slot(capitalise(it), phrase = true) } ?: emojiFor(prevWord)?.let { Slot(it, emoji = true, replaces = "") } ?: n.getOrNull(2)?.let { Slot(it) }
        bar?.setSlots(listOf(left, n.getOrNull(0)?.let { Slot(it, best = true) }, right))
    }

    /** A code of 4 to 8 digits copied in the last two minutes (a one-time password): offered on the bar, one tap to type it. */
    private fun recentCode(): String? {
        if (privateNow()) return null
        val c = app.clipboard.all().firstOrNull { !it.image } ?: return null
        val t = c.text?.trim() ?: return null
        return if (System.currentTimeMillis() - c.time < 120_000 && Regex("\\d{4,8}").matches(t)) t else null
    }

    private fun emojiFor(word: String?): String? {
        if (word == null || word.length < 3 || !prefs.smartEmoji) return null
        return EmojiData.drawable(emojiSearch(word, 1)).firstOrNull()
    }

    /** The word the cursor is in or at the end of (in text that was already written), with how many of its letters are before and after the cursor. */
    private fun wordAroundCursor(): Triple<String, Int, Int>? {
        val b = textBefore(30) ?: return null
        val a = textAfter(30) ?: ""
        var i = b.length; while (i > 0 && Text.isWordChar(b[i - 1])) i--
        var j = 0; while (j < a.length && Text.isWordChar(a[j])) j++
        val lb = b.length - i
        if (lb == 0) return null
        val w = b.substring(i) + a.substring(0, j)
        return if (w.length >= 2) Triple(w, lb, j) else null
    }

    override fun onSlot(slot: Slot) {
        endVoiceText()
        val ic = currentInputConnection ?: return
        if (slot.undo) {
            val swap = translationUndo
            if (swap == null || slot.text != getString(R.string.tr_undo)) { backspace(false); return }
            translationUndo = null
            ic.beginBatchEdit(); ic.deleteSurroundingText(swap.second.length, 0); commitSliced(ic, swap.first); ic.endBatchEdit()
            latest = null; refreshContext(); updateSuggestions()
            return
        }
        if (slot.otp) { ic.commitText(slot.text, 1); latest = null; refreshContext(); updateSuggestions(); return }
        if (slot.translated) { applyLiveTranslation(slot.text); return }
        if (slot.contact) {
            composing.setLength(0); ic.finishComposingText(); ic.deleteSurroundingText(slot.replaces?.length ?: 0, 0); ic.commitText("@" + slot.text + " ", 1)
            latest = null; refreshContext(); updateSuggestions()
            return
        }
        if (slot.replaces != null && !slot.emoji) {
            // A word already in the text: the one the cursor is in or at the end of is swapped for the choice.
            val around = wordAroundCursor()
            if (around != null && around.first == slot.replaces) { ic.deleteSurroundingText(around.second, around.third); ic.commitText(slot.text, 1) }
            latest = null; refreshContext(); updateSuggestions()
            return
        }
        if (slot.emoji && slot.replaces != null) { ic.commitText(slot.text, 1); rememberEmoji(slot.text); refreshContext(); updateSuggestions(); return }
        if (slot.emoji) {
            // The colon and the word typed after it become the emoji.
            ic.beginBatchEdit()
            composing.setLength(0)
            ic.commitText("", 1)
            ic.deleteSurroundingText(1, 0)
            ic.commitText(slot.text, 1)
            ic.endBatchEdit()
            rememberEmoji(slot.text)
            latest = null; lastCorrection = null; autoSpace = false; lastSwipe = null
            refreshContext(); updateShiftFromCursor(); updateSuggestions()
            return
        }
        val swipe = lastSwipe
        if (swipe != null && !slot.literal) {
            // Replace the word just drawn with another reading of the same swipe.
            val back = swipe.inserted.length
            ic.deleteSurroundingText(back, 0)
            val text = if (swipe.inserted.first().isUpperCase()) slot.text.replaceFirstChar { it.titlecase(currentLayout().locale) } else slot.text
            ic.commitText("$text ", 1)
            lastSwipe = SwipeResult(slot.text, "$text ")
            learn(slot.text)
            return
        }
        val hadComposing = composing.isNotEmpty()
        if (hadComposing) { composing.setLength(0) }
        // The word takes the capitals of what was typed; a phrase is added as it is.
        val typed = latest?.typed
        val text = if (typed != null && hadComposing && !slot.phrase) Text.matchCase(typed, slot.text, currentLayout().locale) else slot.text
        ic.commitText("$text ", 1)
        autoSpace = true
        lastCorrection = null
        text.split(' ').filter { it.isNotEmpty() }.forEach { learn(it) }
        latest = null
        refreshContext(); updateShiftFromCursor(); updateSuggestions()
    }

    /** Held on a suggestion: the word typed is added to the dictionary; any other is forgotten if the keyboard had learned it. */
    override fun onSlotLong(slot: Slot) {
        if (slot.emoji || slot.otp || slot.undo || slot.translated || slot.phrase) return
        val word = (slot.replaces ?: slot.text).lowercase()
        val engines = cachedEngines().ifEmpty { listOfNotNull(engine) }
        if (slot.literal) {
            addWord(slot.text)
        } else {
            val had = engines.filter { it.user.count(word) > 0 }
            had.forEach { it.user.forget(word) }
            proper.forget(word)
            Toast.makeText(this, getString(if (had.isEmpty()) R.string.word_unknown_forget else R.string.word_forgotten, slot.text), Toast.LENGTH_SHORT).show()
        }
        updateSuggestions()
    }

    private fun addWord(shown: String) {
        val word = shown.lowercase()
        val engines = cachedEngines().ifEmpty { listOfNotNull(engine) }
        engines.firstOrNull()?.user?.let { it.learn(null, word); it.learn(null, word) }
        engines.forEach { it.user.clearRejected(word) }
        Toast.makeText(this, getString(R.string.word_added, shown), Toast.LENGTH_SHORT).show()
    }

    /** Types [text] in slices: a long text sent to the app in one call can pass the size the system allows and be dropped, or stall the app. */
    private fun commitSliced(ic: android.view.inputmethod.InputConnection, text: String) {
        var i = 0
        while (i < text.length) {
            var end = minOf(i + 2000, text.length)
            if (end < text.length && Character.isHighSurrogate(text[end - 1])) end--
            ic.commitText(text.substring(i, end), 1)
            i = end
        }
    }

    // --- swipe typing -----------------------------------------------------------------------------------------------

    private var previewBusy = false
    private var swipeLive = false

    /** While the finger is still drawing: the word read so far is shown on the bar (the work is dropped when the last one is not done). */
    override fun onSwipePreview(path: List<SwipePoint>) {
        val eng = engine ?: return
        val kb = keyboard ?: return
        if (previewBusy || field != Field.TEXT || page != Page.LETTERS || path.size < 6) return
        previewBusy = true; swipeLive = true
        val centers = kb.letterCenters(); val keyW = kb.keyWidth()
        worker.execute {
            val words = runCatching { eng.swipe.decode(path, centers, keyW, 1) }.getOrDefault(emptyList())
            main.post { previewBusy = false; if (swipeLive && words.isNotEmpty()) bar?.setSlots(listOf(null, Slot(words[0], best = true), null)) }
        }
    }

    override fun onSwipe(path: List<SwipePoint>) {
        swipeLive = false
        val eng = engine ?: return
        val kb = keyboard ?: return
        if (field != Field.TEXT || page != Page.LETTERS) return
        val centers = kb.letterCenters()
        val keyW = kb.keyWidth()
        val shiftOn = shift != 0
        val pts = path.toList()
        worker.execute {
            val words = eng.swipe.decode(pts, centers, keyW, 4)
            main.post { if (words.isNotEmpty()) commitSwipe(words, shiftOn) }
        }
    }

    private fun commitSwipe(words: List<String>, capital: Boolean) {
        val ic = currentInputConnection ?: return
        finishWord(autocorrect = true)
        val before = ic.getTextBeforeCursor(1, 0)
        // A word drawn straight after another word or a letter starts after a space.
        val lead = if (!before.isNullOrEmpty() && before.last().let { it.isLetterOrDigit() || it in ".,!?;:" }) " " else ""
        val best = if (capital) words[0].replaceFirstChar { it.titlecase(currentLayout().locale) } else words[0]
        val inserted = "$best "
        ic.commitText(lead + inserted, 1)
        if (shift == 1) setShift(0)
        lastSwipe = SwipeResult(words[0], inserted)
        lastCorrection = null
        autoSpace = false
        learn(words[0])
        val alt = words.drop(1)
        bar?.setSlots(listOf(alt.getOrNull(1)?.let { Slot(it) }, Slot(best, best = true), alt.getOrNull(0)?.let { Slot(it) }))
        refreshContext()
    }

    // --- bar tools --------------------------------------------------------------------------------------------------

    /** What the SpaceTask menu offers, in the order of the row; none when SpaceTask is switched off. */
    private fun spaceTaskItems(): List<TaskItem> {
        if (!prefs.spaceTask) return emptyList()
        return buildList {
            add(TaskItem("emoji", Icon.EMOJI, getString(R.string.st_emoji)))
            add(TaskItem("gif", Icon.GIF, getString(R.string.st_gif)))
            add(TaskItem("translate", Icon.TRANSLATE, getString(R.string.st_translate)))
            add(TaskItem("clipboard", Icon.CLIPBOARD, getString(R.string.st_clipboard)))
            add(TaskItem("mic", Icon.MIC, getString(R.string.st_voice)))
            add(TaskItem("edit", Icon.EDIT, getString(R.string.st_edit)))
            if (activeLayouts().size > 1 || (Build.VERSION.SDK_INT >= 28 && shouldOfferSwitchingToNextInputMethod())) add(TaskItem("language", Icon.GLOBE, getString(R.string.st_language)))
            add(TaskItem("help", Icon.HELP, getString(R.string.st_help)))
            add(TaskItem("settings", Icon.SETTINGS, getString(R.string.st_settings)))
        }
    }

    override fun onSpaceTask(id: String) {
        when (id) {
            "emoji" -> onTool(Tool.EMOJI)
            "gif" -> onTool(Tool.GIF)
            "translate" -> onTool(Tool.TRANSLATE)
            "clipboard" -> onTool(Tool.CLIPBOARD)
            "mic" -> onTool(Tool.MIC)
            "edit" -> onTool(Tool.EDIT)
            "help" -> onTool(Tool.HELP)
            "settings" -> onTool(Tool.SETTINGS)
            "language" -> switchLanguage()
        }
    }

    override fun onTool(tool: Tool) {
        when (tool) {
            Tool.CLIPBOARD -> {
                if (app.locked()) startActivity(app.unlockIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                else { finishWord(false); showPanel(Panel.CLIPBOARD) }
            }
            Tool.GIF -> { finishWord(false); showPanel(Panel.GIF) }
            Tool.EMOJI -> { finishWord(false); showPanel(Panel.EMOJI) }
            Tool.TRANSLATE -> { if (field == Field.PASSWORD) toastPrivate() else { finishWord(false); showPanel(Panel.TRANSLATE) } }
            Tool.HELP -> { finishWord(false); showPanel(Panel.TUTORIAL) }
            Tool.MIC -> toggleVoice()
            Tool.EDIT -> { finishWord(false); showPanel(Panel.EDIT) }
            Tool.SETTINGS -> startActivity(Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        if (tool != Tool.MIC) bar?.closeTools()
    }

    /** A panel is built the first time it is shown: opening the keyboard does not pay for the five that most sessions never use. */
    private fun ensurePanel(p: Panel) {
        val f = frame ?: return
        val c = colors
        val v: View = when (p) {
            Panel.EMOJI -> if (emoji != null) return else EmojiPanel(this).also { it.listener = emojiListener; c?.let(it::setColors); emoji = it }
            Panel.CLIPBOARD -> if (clipboardPanel != null) return else ClipboardPanel(this, app.clipboard, images).also { it.listener = clipListener2; it.setImagesEnabled(prefs.clipboardImages); c?.let(it::setColors); clipboardPanel = it }
            Panel.GIF -> if (gifPanel != null) return else GifPanel(this, gifRepo, images).also { it.listener = gifListener; c?.let(it::setColors); gifPanel = it }
            Panel.TRANSLATE -> if (translatePanel != null) return else TranslatePanel(this, translator, prefs).also { it.listener = translateListener; c?.let(it::setColors); translatePanel = it }
            Panel.TUTORIAL -> if (tutorialPanel != null) return else TutorialPanel(this).also { it.onBack = { showPanel(Panel.NONE) }; it.onSeen = { prefs.tutorialSeen = Tutorial.VERSION }; c?.let(it::setColors); tutorialPanel = it }
            Panel.EDIT -> if (editPanel != null) return else com.metrowin.keyboard.ui.EditPanel(this).also { it.listener = editListener; c?.let(it::setColors); editPanel = it }
            Panel.NONE -> return
        }
        v.visibility = View.GONE
        f.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** Forgets every panel: the next opening builds it again. */
    private fun dropPanels() {
        emoji?.dismissPopup()
        for (v in listOf(emoji, clipboardPanel, gifPanel, translatePanel, tutorialPanel, editPanel)) (v?.parent as? ViewGroup)?.removeView(v)
        emoji = null; clipboardPanel = null; gifPanel = null; translatePanel = null; tutorialPanel = null; editPanel = null
        panel = Panel.NONE
    }

    /** A panel that fails to open gives the keys back, instead of leaving an empty space or closing the keyboard. */
    private fun showPanel(p: Panel) {
        try { showPanelNow(p) } catch (e: Exception) {
            Log.e(TAG, "panel $p failed", e); com.metrowin.keyboard.ErrorLog.add(applicationContext, e)
            dropPanels()
            showPanelNow(Panel.NONE)
        }
    }

    private fun showPanelNow(p: Panel) {
        ensurePanel(p)
        exitMini()
        exitEmojiSearch()
        val changed = p != panel
        // What was deleted from the clipboard can be taken back only while the panel stays open.
        if (p != Panel.CLIPBOARD && clipboardPanel != null) app.clipboard.forgetUndo()
        panel = p
        exitGifSearch(); strip?.removeAllViews(); strip?.visibility = View.GONE
        if (p != Panel.NONE) { bar?.closeTools(); bar?.setStatus(null) }
        keyboard?.visibility = if (p == Panel.NONE) View.VISIBLE else View.INVISIBLE
        translatePanel?.visibility = if (p == Panel.TRANSLATE) View.VISIBLE else View.GONE
        tutorialPanel?.visibility = if (p == Panel.TUTORIAL) View.VISIBLE else View.GONE
        editPanel?.visibility = if (p == Panel.EDIT) View.VISIBLE else View.GONE
        emoji?.visibility = if (p == Panel.EMOJI) View.VISIBLE else View.GONE
        clipboardPanel?.visibility = if (p == Panel.CLIPBOARD) View.VISIBLE else View.GONE
        gifPanel?.visibility = if (p == Panel.GIF) View.VISIBLE else View.GONE
        // As tall as the keyboard, never more: the panel takes its place and nothing else.
        // The bar has nothing to show above a panel: the panel takes its room too. It stays while the microphone is on, which it says.
        bar?.visibility = if (p == Panel.NONE || voice.isActive) View.VISIBLE else View.GONE
        val h = (keyboard?.measuredHeight ?: 0) + (bar?.takeIf { it.visibility == View.GONE }?.measuredHeight ?: 0)
        val shown: View? = when (p) { Panel.EMOJI -> emoji; Panel.CLIPBOARD -> clipboardPanel; Panel.GIF -> gifPanel; Panel.TRANSLATE -> translatePanel; Panel.TUTORIAL -> tutorialPanel; Panel.EDIT -> editPanel; Panel.NONE -> null }
        shown?.let { v ->
            // A panel that ended up anywhere else comes back: it can never be "open" and not on screen.
            if (v.parent !== frame) { (v.parent as? ViewGroup)?.removeView(v); frame?.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
            if (h > 0 && v.layoutParams.height != h) v.layoutParams = v.layoutParams.apply { height = h }
        }
        when (p) {
            Panel.EMOJI -> emoji?.open(emojiRanked(), favorites(), customEmoticons())
            Panel.CLIPBOARD -> { clipBadge = false; bar?.setBadge(false); clipboardPanel?.refresh() }
            Panel.TRANSLATE -> translatePanel?.open()
            Panel.EDIT -> editPanel?.open()
            Panel.TUTORIAL -> tutorialPanel?.open(Tutorial.startIndex(prefs.tutorialSeen))
            Panel.GIF -> { gifPanel?.setLanguage(currentLayout().locale.language); gifPanel?.openFresh() }
            Panel.NONE -> {}
        }
        if (changed) { if (shown != null) shown.appear(fromY = resources.displayMetrics.density * 24) else keyboard?.appear(ms = 120) }
        updateActionRow()
        if (p == Panel.NONE) updateSuggestions()
    }

    // --- editing ----------------------------------------------------------------------------------------------------

    private val editListener = object : com.metrowin.keyboard.ui.EditPanel.Listener {
        override fun onBack() = showPanel(Panel.NONE)

        override fun onAction(id: String) {
            finishWord(false)
            val rules = app.rules
            when (id) {
                "undo" -> edit.undo(); "redo" -> edit.redo()
                "addWord" -> {
                    val w = currentInputConnection?.getSelectedText(0)?.toString()?.trim()?.ifEmpty { null } ?: wordAroundCursor()?.first
                    if (w != null && w.length <= 40 && w.all { Text.isWordChar(it) || Text.isApostrophe(it) }) addWord(w)
                    else Toast.makeText(this@MetroWinIME, R.string.ed_no_word, Toast.LENGTH_SHORT).show()
                }
                "selectAll" -> edit.selectAll(); "selectWord" -> edit.selectWord(); "selectLine" -> edit.selectLine()
                "cut" -> edit.cut(); "copy" -> edit.copy(); "paste" -> edit.paste()
                "pastePlain" -> edit.pastePlain((getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@MetroWinIME))
                "case" -> edit.cycleCase(currentLayout().locale)
                "delWord" -> edit.deleteWord(); "delLine" -> edit.deleteLine()
                "restore" -> if (!edit.restore()) Toast.makeText(this@MetroWinIME, R.string.ed_nothing_deleted, Toast.LENGTH_SHORT).show()
                "spell" -> {
                    val engines = cachedEngines().ifEmpty { listOfNotNull(engine) }
                    if (!edit.nextError { w -> engines.any { it.dictionary.contains(w) || it.user.count(w) > 0 } }) Toast.makeText(this@MetroWinIME, R.string.ed_no_errors, Toast.LENGTH_SHORT).show()
                }
                "up" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_UP); "down" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_DOWN)
                "left" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_LEFT); "right" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_RIGHT)
                "wordLeft" -> edit.moveWord(-1); "wordRight" -> edit.moveWord(1)
                "home" -> edit.lineEdge(false); "end" -> edit.lineEdge(true); "docStart" -> edit.textEdge(false); "docEnd" -> edit.textEdge(true)
                "tab" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_TAB); "esc" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_ESCAPE)
                "ctrl" -> stickyCtrl = !stickyCtrl; "alt" -> stickyAlt = !stickyAlt
                "autocorrect" -> prefs.putBoolean(K.AUTOCORRECT, !prefs.autocorrect)
                "suggestions" -> prefs.putBoolean(K.SUGGESTIONS, !prefs.suggestions)
                "incognito" -> { prefs.incognito = !prefs.incognito; classify(currentInputEditorInfo) }
                "oneHand" -> prefs.oneHand = when (prefs.oneHand) { "off" -> "left"; "left" -> "right"; else -> "off" }
                "translateLive" -> prefs.putBoolean(K.TRANSLATE_LIVE, !prefs.translateLive)
                "profile" -> app.profiles.next()?.let { app.profiles.apply(it) }
                "appNoSuggest" -> { pkg?.let { rules.toggle(it, AppRules.NO_SUGGEST) }; classify(currentInputEditorInfo) }
                "appNoAutocorrect" -> pkg?.let { rules.toggle(it, AppRules.NO_AUTOCORRECT) }
                "appPrivate" -> { pkg?.let { rules.toggle(it, AppRules.PRIVATE) }; classify(currentInputEditorInfo) }
                "appNoClip" -> pkg?.let { rules.toggle(it, AppRules.NO_CLIP) }
                "appGifLink" -> pkg?.let { rules.toggle(it, AppRules.GIF_LINK) }
                "appHeight" -> pkg?.let { p ->
                    val steps = listOf(0, 80, 90, 110, 120, 140)
                    rules.set(p, AppRules.HEIGHT, steps[(steps.indexOf(rules.int(p, AppRules.HEIGHT)).coerceAtLeast(0) + 1) % steps.size])
                    scheduleRefresh()
                }
                "settings" -> startActivity(Intent(this@MetroWinIME, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            lastCorrection = null
            main.postDelayed({ refreshContext(); updateSuggestions() }, 40)
            editPanel?.refresh()
        }

        override fun stateOf(id: String): Boolean? = when (id) {
            "ctrl" -> stickyCtrl; "alt" -> stickyAlt
            "autocorrect" -> prefs.autocorrect; "suggestions" -> prefs.suggestions; "incognito" -> prefs.incognito
            "oneHand" -> prefs.oneHand != "off"; "translateLive" -> prefs.translateLive
            "appNoSuggest" -> app.rules.bool(pkg, AppRules.NO_SUGGEST); "appNoAutocorrect" -> app.rules.bool(pkg, AppRules.NO_AUTOCORRECT)
            "appPrivate" -> app.rules.bool(pkg, AppRules.PRIVATE); "appNoClip" -> app.rules.bool(pkg, AppRules.NO_CLIP); "appGifLink" -> app.rules.bool(pkg, AppRules.GIF_LINK)
            "appHeight" -> app.rules.int(pkg, AppRules.HEIGHT) > 0
            "profile" -> app.profiles.current != null
            else -> null
        }

        override fun labelOf(id: String): String? = when (id) {
            "oneHand" -> getString(when (prefs.oneHand) { "left" -> R.string.q_one_hand_left; "right" -> R.string.q_one_hand_right; else -> R.string.q_one_hand_off })
            "appHeight" -> app.rules.int(pkg, AppRules.HEIGHT).let { if (it == 0) getString(R.string.q_height_default) else getString(R.string.q_height_value, it) }
            "profile" -> app.profiles.current?.let { getString(R.string.q_profile_value, it) } ?: getString(R.string.q_profile_none)
            else -> null
        }
    }

    // Hardware keyboards: Ctrl+Z / Y / A / X / C / V and Ctrl+Space (next language) while the keyboard is the active input method.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.isCtrlPressed && !event.isAltPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_Z -> { if (event.isShiftPressed) edit.redo() else edit.undo(); return true }
                KeyEvent.KEYCODE_Y -> { edit.redo(); return true }
                KeyEvent.KEYCODE_SPACE -> { switchLanguage(); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // --- emoji ------------------------------------------------------------------------------------------------------

    private val emojiListener = object : EmojiPanel.Listener {
        override fun onEmoji(text: String) {
            lastEdit = SystemClock.uptimeMillis()
            currentInputConnection?.commitText(tonePref(text), 1)
            rememberEmoji(text)
            lastSwipe = null
        }
        override fun onBackspace() = sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        override fun onBack() = showPanel(Panel.NONE)
        override fun onSearch() = enterEmojiSearch()
        override fun isFavorite(emoji: String) = emoji in favorites()
        override fun onFavorite(emoji: String) {
            val now = favorites().let { if (emoji in it) it - emoji else it + emoji }
            prefs.putString(K.EMOJI_FAVORITES, now.joinToString("\u001F"))
            this@MetroWinIME.emoji?.open(emojiRanked(), favorites(), customEmoticons())
        }
        override fun onTone(base: String, chosen: String) {
            val lines = prefs.string("emoji_tones").lineSequence().filter { it.isNotBlank() && !it.startsWith(base + "=") }.toList() + "$base=$chosen"
            prefs.putString("emoji_tones", lines.takeLast(60).joinToString("\n"))
        }
    }

    private fun rememberEmoji(text: String) {
        if (privateNow()) return
        prefs.emojiRecent = (listOf(text) + prefs.emojiRecent.filter { it != text }).take(32)
        val c = emojiCounts(); c[text] = (c[text] ?: 0) + 1
        prefs.putString(K.EMOJI_COUNTS, c.entries.sortedByDescending { it.value }.take(80).joinToString("\u001F") { it.key + ":" + it.value })
    }

    private fun emojiCounts(): MutableMap<String, Int> = prefs.string(K.EMOJI_COUNTS).split('\u001F').mapNotNull { s -> val i = s.lastIndexOf(':'); if (i > 0) s.substring(0, i) to (s.substring(i + 1).toIntOrNull() ?: 0) else null }.toMap().toMutableMap()

    /** The emoji of the first tab: the most used, with the newest ahead of equally used ones. */
    private fun emojiRanked(): List<String> {
        val counts = emojiCounts(); val recent = prefs.emojiRecent
        return (recent + counts.keys).distinct().sortedByDescending { (counts[it] ?: 0) * 2.0 + (32 - recent.indexOf(it).let { i -> if (i < 0) 32 else i }) / 32.0 }.take(40)
    }

    private fun favorites(): List<String> = prefs.string(K.EMOJI_FAVORITES).split('\u001F').filter { it.isNotEmpty() }
    private fun customEmoticons(): List<String> = prefs.customEmoticons.split('\n', ' ').map { it.trim() }.filter { it.isNotEmpty() }

    /** The skin tone the user last chose for [base], if any: tapping the plain emoji types that one. */
    private fun tonePref(base: String): String = prefs.string("emoji_tones").lineSequence().firstOrNull { it.startsWith(base + "=") }?.substringAfter('=') ?: base

    private fun emojiSearch(q: String, limit: Int): List<String> {
        val langs = (listOf(currentLayout().locale.language) + activeLayouts().map { it.locale.language }).distinct()
        return langs.flatMap { EmojiIndex.load(this, it).search(q, limit) }.distinct().take(limit)
    }

    private fun emojiIndex() = EmojiIndex.load(this, currentLayout().locale.language)

    /** The word after a colon that is being typed, if the smart emoji search is on and the colon starts a word (not "http:"). */
    private fun emojiWanted(): String? {
        if (!prefs.smartEmoji || !predictionOn || composing.length < 2) return null
        val before = currentInputConnection?.getTextBeforeCursor(composing.length + 2, 0) ?: return null
        val colon = before.length - composing.length - 1
        if (colon < 0 || before[colon] != ':') return null
        return if (colon == 0 || before[colon - 1].isWhitespace()) composing.toString() else null
    }

    // --- emoji search -----------------------------------------------------------------------------------------------

    /** The search is typed with the keyboard itself: the results are a strip above the keys and the bar shows the words typed. */
    private fun enterEmojiSearch() {
        val results = emojiResults ?: return
        showPanel(Panel.NONE)
        emojiSearching = true
        emojiQuery.setLength(0)
        (results.parent as? ViewGroup)?.removeView(results)
        strip?.removeAllViews(); strip?.addView(results, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)); strip?.visibility = View.VISIBLE
        showEmojiQuery()
    }

    private fun exitEmojiSearch() {
        if (!emojiSearching) return
        emojiSearching = false
        bar?.setStatus(null)
        strip?.removeAllViews(); strip?.visibility = View.GONE
    }

    private fun typeIntoEmojiSearch(text: String) {
        emojiQuery.append(text)
        showEmojiQuery()
    }

    private fun showEmojiQuery() {
        val q = emojiQuery.toString().trim()
        val found = if (q.isEmpty()) prefs.emojiRecent else EmojiData.drawable(emojiSearch(q, 80))
        bar?.setStatus(getString(R.string.emoji_search_prefix) + " " + emojiQuery.toString().ifEmpty { "…" })
        emojiResults?.setResults(found, q.isNotEmpty() && found.isEmpty())
    }

    // --- clipboard --------------------------------------------------------------------------------------------------

    private val clipListener2 = object : ClipboardPanel.Listener {
        override fun onPaste(item: ClipItem) {
            val ic = currentInputConnection ?: return
            if (!item.image) { ic.commitText(item.text.orEmpty(), 1); return }
            val file = app.clipboard.imageFile(item) ?: return
            if (!ContentSender.send(this@MetroWinIME, ic, currentInputEditorInfo, file, ContentSender.mimeOf(file), "image")) {
                Toast.makeText(this@MetroWinIME, R.string.clipboard_no_images, Toast.LENGTH_SHORT).show()
            }
        }
        override fun onAddImage() {
            startActivity(Intent(this@MetroWinIME, HelperActivity::class.java).putExtra(HelperActivity.EXTRA_MODE, HelperActivity.MODE_CLIP_IMAGE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        override fun onBack() = showPanel(Panel.NONE)
        override fun onPasteText(text: String) { currentInputConnection?.commitText(text, 1) }
        override fun onSearch() = enterMini("clipSearch", null)
        override fun onEdit(item: ClipItem) = enterMini("clipEdit", item)
        override fun onTag(item: ClipItem) = enterMini("clipTag", item)
        override fun onKindAction(kind: com.metrowin.keyboard.clipboard.ClipKind, text: String) {
            val intent = when (kind) {
                com.metrowin.keyboard.clipboard.ClipKind.URL -> Intent(Intent.ACTION_VIEW, android.net.Uri.parse(if (text.startsWith("www.", true)) "https://$text" else text))
                com.metrowin.keyboard.clipboard.ClipKind.PHONE -> Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:" + text.filter { it.isDigit() || it == '+' }))
                com.metrowin.keyboard.clipboard.ClipKind.EMAIL -> Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("mailto:$text"))
                else -> return
            }
            runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    // --- a small text typed with the keyboard: a clipboard search, an edit, a tag --------------------------------

    /** The keyboard types into a small field above the keys instead of the app: [kind] says which, [item] is the clipboard item being edited. */
    private fun enterMini(kind: String, item: ClipItem?) {
        showPanel(Panel.NONE)
        val start = when (kind) { "clipEdit" -> item?.text.orEmpty(); "clipTag" -> item?.tag.orEmpty(); else -> "" }
        mini = Mini(kind, StringBuilder(start), item)
        val view: View? = if (kind == "clipSearch") clipResults else miniField
        (view?.parent as? ViewGroup)?.removeView(view)
        strip?.removeAllViews(); view?.let { strip?.addView(it, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
        strip?.visibility = View.VISIBLE
        showMini()
    }

    private fun showMini() {
        val m = mini ?: return
        val q = m.buffer.toString()
        when (m.kind) {
            "clipSearch" -> {
                val found = app.clipboard.search(q)
                bar?.setStatus(getString(R.string.clip_search_prefix) + " " + q.ifEmpty { "…" })
                clipResults?.setResults(found, q.isNotEmpty() && found.isEmpty())
            }
            else -> {
                bar?.setStatus(getString(R.string.mini_hint))
                miniField?.show(getString(if (m.kind == "clipTag") R.string.clip_tag_prompt else R.string.clip_edit_prompt), q)
            }
        }
    }

    private fun exitMini() {
        if (mini == null) return
        mini = null
        bar?.setStatus(null)
        strip?.removeAllViews(); strip?.visibility = View.GONE
    }

    private fun miniType(text: String) { mini?.buffer?.append(text); showMini() }

    private fun miniBackspace() {
        val m = mini ?: return
        if (m.buffer.isNotEmpty()) m.buffer.deleteCharAt(m.buffer.length - 1) else if (m.kind == "clipSearch") { exitMini(); showPanel(Panel.CLIPBOARD); return }
        showMini()
    }

    private fun miniEnter() {
        val m = mini ?: return
        val text = m.buffer.toString()
        exitMini()
        when (m.kind) {
            "clipEdit" -> m.item?.let { app.clipboard.setText(it.id, text) }
            "clipTag" -> m.item?.let { app.clipboard.setTag(it.id, text) }
        }
        showPanel(Panel.CLIPBOARD)
        clipboardPanel?.setQuery(if (m.kind == "clipSearch") text else null)
    }

    /** Takes what was just copied into the history (text and pictures), unless the field it came from is private. */
    private fun captureClip(copied: Boolean) {
        if (!prefs.clipboard || field == Field.PASSWORD || privateNow() || app.rules.bool(pkg, AppRules.NO_CLIP)) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip: ClipData = runCatching { cm.primaryClip }.getOrNull() ?: return
        if (clip.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true) return
        if (clip.itemCount == 0) return
        val item = clip.getItemAt(0)
        val desc = clip.description
        val uri = item.uri
        if (uri != null && desc.hasMimeType("image/*")) {
            if (!prefs.clipboardImages) return
            val mime = desc.getMimeType(0)
            val ext = mime.substringAfter('/', "img").substringBefore('+')
            // A thread of its own: the picture comes from another app, which may never answer.
            Thread { runCatching { contentResolver.openInputStream(uri)?.let { app.clipboard.addImage(it, ext) } } }.start()
            return
        }
        val text = runCatching { item.coerceToText(this) }.getOrNull()?.toString().orEmpty()
        if (text.isNotBlank() && app.clipboard.addText(text, copied, codeLifetime(text)) && panel != Panel.CLIPBOARD) {
            clipBadge = true
            if (Tool.from(prefs.quickTool) == Tool.CLIPBOARD) bar?.setBadge(true)
        }
    }

    /** A code of 4 to 8 digits (a one-time password) is not kept for long: how long, in ms, or 0 for the usual way. */
    private fun codeLifetime(text: String) = if (prefs.clipOtpSeconds > 0 && Regex("\\d{4,8}").matches(text.trim())) prefs.clipOtpSeconds * 1000L else 0L

    private fun toastPrivate() = Toast.makeText(this, R.string.tr_private_field, Toast.LENGTH_SHORT).show()

    // --- translation as you type ------------------------------------------------------------------------------------

    private val liveTranslator by lazy { Translator(prefs) }
    private var liveSource = ""
    private val liveRun = Runnable { startLiveTranslation() }

    /** With "translate as I type" on, a pause after a space translates the sentence being written; the bar offers the result. */
    private fun scheduleLive() {
        main.removeCallbacks(liveRun)
        if (prefs.translateLive && field == Field.TEXT && !privateNow() && composing.isEmpty() && panel == Panel.NONE && liveTranslator.problem() == null) main.postDelayed(liveRun, 900)
    }

    private fun startLiveTranslation() {
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(300, 0)?.toString() ?: return
        val body = before.trimEnd().trimEnd('.', '!', '?')
        val from = body.lastIndexOfAny(charArrayOf('.', '!', '?', '\n')) + 1
        val source = before.substring(from)
        if (source.trim().length < 12) return
        liveSource = source
        liveTranslator.translate(source.trim(), Providers.AUTO, prefs.translateTarget) { r ->
            r.onSuccess { t ->
                if (liveSource != source || composing.isNotEmpty() || t.text.equals(source.trim(), true)) return@onSuccess
                val short = if (t.text.length > 60) t.text.take(58) + "…" else t.text
                bar?.setSlots(listOf(null, Slot(t.text, translated = true, best = true).copy(text = t.text), null))
                liveShown = short
            }
        }
    }
    private var liveShown = ""

    private fun applyLiveTranslation(result: String) {
        val ic = currentInputConnection ?: return
        val source = liveSource
        val before = ic.getTextBeforeCursor(source.length, 0)?.toString()
        if (before == source) {
            val lead = source.takeWhile { it.isWhitespace() }; val trail = source.takeLastWhile { it.isWhitespace() }
            ic.beginBatchEdit(); ic.deleteSurroundingText(source.length, 0); ic.commitText(lead + result + trail, 1); ic.endBatchEdit()
        }
        liveSource = ""
        refreshContext(); updateSuggestions()
    }

    // --- translation ------------------------------------------------------------------------------------------------

    private val translateListener = object : TranslatePanel.Listener {
        override fun onBack() = showPanel(Panel.NONE)

        override fun readField(): Pair<String, Boolean> {
            val ic = currentInputConnection ?: return "" to false
            // A selection of a whole document would cross the binder in one piece: the app answers with an error, or not for seconds.
            val selected = runCatching { ic.getSelectedText(0)?.toString().orEmpty() }.getOrDefault("").take(Providers.MAX_CHARS)
            if (selected.isNotEmpty()) return selected to true
            val before = ic.getTextBeforeCursor(4000, 0)?.toString().orEmpty()
            val after = ic.getTextAfterCursor(4000, 0)?.toString().orEmpty()
            return (before + after) to false
        }

        override fun readClipboard(): String? = app.clipboard.all().firstOrNull { !it.image }?.text?.take(Providers.MAX_CHARS)

        override fun replace(text: String, wasSelection: Boolean) {
            val ic = currentInputConnection ?: return
            runCatching {
                ic.beginBatchEdit()
                try {
                    val old = if (wasSelection) ic.getSelectedText(0)?.toString().orEmpty() else {
                        // The whole field was translated: replace all of it.
                        val before = ic.getTextBeforeCursor(4000, 0)?.toString().orEmpty()
                        val after = ic.getTextAfterCursor(4000, 0)?.toString().orEmpty()
                        ic.deleteSurroundingText(before.length, after.length)
                        before + after
                    }
                    commitSliced(ic, text)
                    translationUndo = if (old.isEmpty() || text.isEmpty()) null else old to text
                } finally { ic.endBatchEdit() }
            }
            showPanel(Panel.NONE)
        }

        override fun insert(text: String) {
            val ic = currentInputConnection ?: return
            runCatching {
                val before = ic.getTextBeforeCursor(1, 0)
                ic.beginBatchEdit()
                try { commitSliced(ic, (if (!before.isNullOrEmpty() && !before.last().isWhitespace()) " " else "") + text) } finally { ic.endBatchEdit() }
            }
            showPanel(Panel.NONE)
        }

        override fun copy(text: String) {
            val ok = runCatching { (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("translation", text)) }.isSuccess
            if (ok) Toast.makeText(this@MetroWinIME, R.string.tr_copied, Toast.LENGTH_SHORT).show()
        }

        override fun openSettings() {
            startActivity(Intent(this@MetroWinIME, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        override fun loadPair(): Pair<String, String>? {
            val s = app.rules.str(pkg, AppRules.TR_SRC); val t = app.rules.str(pkg, AppRules.TR_TGT)
            return if (s != null && t != null) s to t else null
        }

        override fun savePair(source: String, target: String) { pkg?.let { app.rules.set(it, AppRules.TR_SRC, source); app.rules.set(it, AppRules.TR_TGT, target) } }

        override fun isPrivate() = privateNow()
    }

    // --- GIF --------------------------------------------------------------------------------------------------------

    private val gifListener = object : GifPanel.Listener {
        override fun onGif(item: GifItem) = sendGif(item)
        override fun onBack() = showPanel(Panel.NONE)
        override fun onOpenSettings() { startActivity(Intent(this@MetroWinIME, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        override fun onSearch() = enterGifSearch()
        override fun favorites() = gifList(K.GIF_FAVORITES)
        override fun recents() = gifList(K.GIF_RECENT)
        override fun onToggleFavorite(item: GifItem): Boolean {
            val now = gifList(K.GIF_FAVORITES)
            val has = now.any { it.fullUrl == item.fullUrl }
            saveGifList(K.GIF_FAVORITES, if (has) now.filter { it.fullUrl != item.fullUrl } else listOf(item) + now)
            return !has
        }
    }

    private fun gifList(key: String): List<GifItem> = runCatching {
        val a = org.json.JSONArray(prefs.string(key, "[]"))
        (0 until a.length()).map { a.getJSONObject(it).let { o -> GifItem(o.getString("p"), o.getString("f"), o.optString("t")) } }
    }.getOrDefault(emptyList())

    private fun saveGifList(key: String, items: List<GifItem>) {
        val a = org.json.JSONArray()
        items.take(60).forEach { a.put(org.json.JSONObject().put("p", it.previewUrl).put("f", it.fullUrl).put("t", it.title)) }
        prefs.putString(key, a.toString())
    }

    private fun rememberGif(item: GifItem) {
        if (privateNow()) return
        saveGifList(K.GIF_RECENT, (listOf(item) + gifList(K.GIF_RECENT).filter { it.fullUrl != item.fullUrl }).take(30))
    }

    private fun sendGif(item: GifItem) {
        rememberGif(item)
        val info = currentInputEditorInfo
        val canSend = ContentSender.supports(info, "image/gif") && !app.rules.bool(pkg, AppRules.GIF_LINK)
        if (!canSend) {
            // The app takes no pictures: give the link instead, which most chats turn into the GIF.
            if (prefs.gifLinkFallback && item.fullUrl.startsWith("https://")) { currentInputConnection?.commitText(item.fullUrl + " ", 1); exitGifSearch(); showPanel(Panel.NONE) }
            else Toast.makeText(this, R.string.gif_not_supported, Toast.LENGTH_SHORT).show()
            return
        }
        gifRepo.prepare(item) { r ->
            r.onSuccess { f ->
                if (ContentSender.send(this, currentInputConnection, currentInputEditorInfo, f, "image/gif", item.title.ifBlank { "GIF" })) { exitGifSearch(); showPanel(Panel.NONE) }
                else Toast.makeText(this, R.string.gif_not_supported, Toast.LENGTH_SHORT).show()
            }.onFailure { Toast.makeText(this, R.string.gif_error, Toast.LENGTH_SHORT).show() }
        }
    }

    /** The search is typed with the keyboard itself: the panel becomes a strip above the keys and the bar shows the words typed. */
    private fun enterGifSearch() {
        val p = gifPanel ?: return
        gifSearching = true
        gifQuery.setLength(0)
        (p.parent as? ViewGroup)?.removeView(p)
        p.visibility = View.VISIBLE
        p.setStrip(true)
        strip?.removeAllViews(); strip?.addView(p, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)); strip?.visibility = View.VISIBLE
        keyboard?.visibility = View.VISIBLE
        gifPanel?.visibility = View.VISIBLE
        showGifQuery()
    }

    private fun exitGifSearch() {
        if (!gifSearching) return
        gifSearching = false
        bar?.setStatus(null)
        val p = gifPanel ?: return
        (p.parent as? ViewGroup)?.removeView(p)
        p.setStrip(false)
        frame?.addView(p, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        strip?.visibility = View.GONE
    }

    private val gifSearchRun = Runnable { gifPanel?.run(gifQuery.toString().ifBlank { null }) }

    private fun typeIntoGifSearch(text: String) {
        gifQuery.append(text)
        showGifQuery()
        main.removeCallbacks(gifSearchRun)
        main.postDelayed(gifSearchRun, 600)
    }

    private fun showGifQuery() {
        bar?.setStatus(getString(R.string.gif_search_prefix) + " " + gifQuery.toString().ifEmpty { "…" })
        main.removeCallbacks(gifSearchRun)
        main.postDelayed(gifSearchRun, 600)
    }

    // --- voice ------------------------------------------------------------------------------------------------------

    private fun toggleVoice() {
        if (voice.isActive) { voice.stop(); voicePaused = true } else { voicePaused = false; finishWord(false); voice.start(voiceTag()) }
    }

    internal val voiceCallbacks = object : VoiceInput.Callbacks {
        override fun onListening(on: Boolean) {
            if (!on) endVoiceText()
            bar?.setVoiceActive(on)
            bar?.setStatus(if (on) voiceStatus() else if (voicePaused) getString(R.string.voice_paused) else null)
        }
        // What is heard is written in the field as it comes, as the text being composed; the bar only says that it listens.
        override fun onPartial(text: String) {
            val ic = currentInputConnection ?: return
            if (!voiceText) startVoiceText(ic, text)
            ic.setComposingText(voiceLead + voiceCase(text), 1)
        }
        override fun onResult(text: String) {
            val ic = currentInputConnection ?: return
            val said = if (prefs.voiceCommands) VoiceCommands.process(text, voiceTag()) else VoiceCommands.Result(text, 0)
            if (said.deleteWords > 0) { endVoiceText(); repeat(said.deleteWords) { edit.deleteWord() }; return }
            val spoken = if (prefs.voicePunct) VoiceCommands.polish(said.text, currentLayout().locale) else said.text
            if (spoken.isBlank()) return
            if (!voiceText) startVoiceText(ic, spoken)
            ic.commitText(voiceLead + voiceCase(spoken) + " ", 1)
            voiceText = false
            if (shift == 1) setShift(0)
            refreshContext(); updateShiftFromCursor()
            bar?.setStatus(if (voice.isActive) voiceStatus() else null)
        }
        override fun onNeedPermission() {
            Toast.makeText(this@MetroWinIME, R.string.voice_permission, Toast.LENGTH_LONG).show()
            startActivity(Intent(this@MetroWinIME, HelperActivity::class.java).putExtra(HelperActivity.EXTRA_MODE, HelperActivity.MODE_MIC).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        override fun onUnavailable() { Toast.makeText(this@MetroWinIME, R.string.voice_unavailable, Toast.LENGTH_LONG).show() }
        override fun onError(code: Int) { Toast.makeText(this@MetroWinIME, getString(R.string.voice_error, code), Toast.LENGTH_SHORT).show() }
    }

    private var voiceText = false
    private var voicePaused = false
    private var voiceTagOverride: String? = null
    private fun voiceTag() = voiceTagOverride ?: currentLayout().locale.toLanguageTag()
    private fun voiceStatus() = getString(R.string.voice_listening) + " · " + Locale.forLanguageTag(voiceTag()).language.uppercase() + "  ⟲"

    /** The status text was tapped while listening: dictate in the next of the active languages. */
    override fun onStatusTap() {
        if (updateNotice) { clearUpdateNotice(); startActivity(Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return }
        if (!voice.isActive) return
        val tags = activeLayouts().map { it.locale.toLanguageTag() }.distinct()
        if (tags.size < 2) return
        voiceTagOverride = tags[(tags.indexOf(voiceTag()) + 1) % tags.size]
        voice.stop()
        main.postDelayed({ voicePaused = false; voice.start(voiceTag()) }, 300)
    }
    private var voiceLead = ""
    private var voiceCapital = false

    /** Decides, before the first word of a phrase is written, whether it needs a space before it and a capital. */
    private fun startVoiceText(ic: android.view.inputmethod.InputConnection, text: String) {
        val before = ic.getTextBeforeCursor(1, 0)
        voiceLead = if (!before.isNullOrEmpty() && !before.last().isWhitespace()) " " else ""
        voiceCapital = shift != 0 || text.firstOrNull()?.isLowerCase() == true && isSentenceStart()
        voiceText = true
    }

    private fun voiceCase(text: String) = if (voiceCapital) text.replaceFirstChar { it.titlecase(currentLayout().locale) } else text

    /** A key, a suggestion or the end of dictation arrives: what was heard so far stays in the field as normal text. */
    private fun endVoiceText() {
        if (!voiceText) return
        voiceText = false
        currentInputConnection?.finishComposingText()
    }

    private fun isSentenceStart(): Boolean {
        val info = currentInputEditorInfo ?: return false
        return (currentInputConnection?.getCursorCapsMode(info.inputType) ?: 0) != 0
    }

    private companion object { const val TAG = "MetroWinIME"
        val CLOSERS = mapOf("(" to ")", "[" to "]", "{" to "}", "\"" to "\"", "«" to "»", "“" to "”") }
}
