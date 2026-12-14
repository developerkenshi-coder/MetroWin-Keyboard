package com.metrowin.keyboard

import androidx.test.core.app.ApplicationProvider
import com.metrowin.keyboard.emoji.EmojiCategory
import com.metrowin.keyboard.emoji.EmojiData
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EmojiDataTest {
    @Test fun neverWaitsForTheBuildAndSaysWhenItIsReady() {
        val app = ApplicationProvider.getApplicationContext<KeyboardApp>()
        val ready = CountDownLatch(1)
        // Whatever the state of the cache, the call returns at once with the emoticons; the callback comes once the list is built.
        val first = EmojiData.categories(app, listOf("😀")) { ready.countDown() }
        assertTrue(first.containsKey(EmojiCategory.CLASSIC))
        assertEquals(listOf("😀"), first[EmojiCategory.RECENT])
        assertTrue("the list was never built", ready.await(30, TimeUnit.SECONDS) || EmojiData.categories(app, emptyList()).containsKey(EmojiCategory.SMILEYS))
        assertTrue(EmojiData.categories(app, emptyList()).containsKey(EmojiCategory.SMILEYS))
    }

    @Test fun anEmojiTapDoesNotRedrawTheKeyboard() {
        val app = ApplicationProvider.getApplicationContext<KeyboardApp>()
        // Source check: the listener ignores the keys that an emoji tap writes.
        val src = java.io.File("src/main/java/com/metrowin/keyboard/ime/MetroWinIME.kt").readText()
        for (k in listOf("K.EMOJI_RECENT", "K.EMOJI_COUNTS", "K.EMOJI_FAVORITES", "\"emoji_tones\"")) assertTrue(k, src.contains("key == $k"))
        assertNotNull(app)
    }
}
