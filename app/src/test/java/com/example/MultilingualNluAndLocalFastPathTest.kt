package com.example

import com.example.core.GlobalNavAction
import com.example.core.MediaAction
import com.example.core.MultilingualNlu
import com.example.core.NluIntent
import com.example.core.TaskContextSnapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MultilingualNluAndLocalFastPathTest {

    @Before
    fun setup() {
        MultilingualNlu.clearReferents()
    }

    @After
    fun tearDown() {
        MultilingualNlu.clearReferents()
    }

    @Test
    fun `parses media controls in English and Hinglish without dropping into cloud chat`() {
        val pauseVideo = MultilingualNlu.parse("pause video")
        assertTrue(pauseVideo is NluIntent.MediaControl)
        assertEquals(MediaAction.PAUSE, (pauseVideo as NluIntent.MediaControl).action)

        val playMusic = MultilingualNlu.parse("play video")
        assertTrue(playMusic is NluIntent.MediaControl)
        assertEquals(MediaAction.PLAY, (playMusic as NluIntent.MediaControl).action)

        val nextTrack = MultilingualNlu.parse("next video")
        assertTrue(nextTrack is NluIntent.MediaControl)
        assertEquals(MediaAction.NEXT, (nextTrack as NluIntent.MediaControl).action)

        // Pure bare "Pause" continues to route to Interrupt
        assertTrue(MultilingualNlu.parse("Pause") is NluIntent.Interrupt)
    }

    @Test
    fun `parses global navigation volume percent and in-app controls locally`() {
        val back = MultilingualNlu.parse("peeche jao")
        assertTrue(back is NluIntent.GlobalNav)
        assertEquals(GlobalNavAction.BACK, (back as NluIntent.GlobalNav).action)

        val home = MultilingualNlu.parse("go home")
        assertTrue(home is NluIntent.GlobalNav)
        assertEquals(GlobalNavAction.HOME, (home as NluIntent.GlobalNav).action)

        val vol = MultilingualNlu.parse("volume 50 percent")
        assertTrue(vol is NluIntent.SetVolumePercent)
        assertEquals(50, (vol as NluIntent.SetVolumePercent).percent)

        val searchInApp = MultilingualNlu.parse("search lofi beats")
        assertTrue(searchInApp is NluIntent.InAppSearch)
        assertEquals("lofi beats", (searchInApp as NluIntent.InAppSearch).query)

        val section = MultilingualNlu.parse("settings kholo")
        assertTrue(section is NluIntent.InAppOpenSection)
        assertEquals("settings", (section as NluIntent.InAppOpenSection).section)

        val selectSecond = MultilingualNlu.parse("open second video")
        assertTrue(selectSecond is NluIntent.InAppSelectItem)
        assertEquals(1, (selectSecond as NluIntent.InAppSelectItem).index)
    }

    @Test
    fun `safety guards still block negations questions and quotes for new fast-path commands`() {
        assertTrue(MultilingualNlu.parse("Don't pause video") is NluIntent.NegatedAction)
        assertTrue(MultilingualNlu.parse("Go home mat karo") is NluIntent.NegatedAction)
        assertTrue(MultilingualNlu.parse("How does volume 50% work?") is NluIntent.QuestionOnly)
        assertTrue(MultilingualNlu.parse("Translate 'go back'") is NluIntent.QuotedOrTranslation)
    }

    @Test
    fun `task context snapshot tracks active foreground app search and visible referents`() {
        val snap = TaskContextSnapshot(
            currentApp = "YouTube",
            currentPackage = "com.google.android.youtube",
            lastSearchQuery = "lofi beats",
            lastVisibleItems = listOf("Lofi Hip Hop Radio", "Night Study Beats"),
            lastAction = "Search",
            updatedAtMs = 42_000L
        )
        assertEquals("YouTube", snap.currentApp)
        assertEquals(2, snap.lastVisibleItems.size)
        assertEquals("lofi beats", snap.lastSearchQuery)
    }
}
