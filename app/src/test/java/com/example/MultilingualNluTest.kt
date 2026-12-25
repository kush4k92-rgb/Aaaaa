package com.example

import com.example.core.MultilingualNlu
import com.example.core.NluIntent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MultilingualNluTest {

    @Before
    fun setup() {
        MultilingualNlu.clearReferents()
    }

    @After
    fun tearDown() {
        MultilingualNlu.clearReferents()
    }

    @Test
    fun `romanized and devanagari speech aliases normalize to youtube`() {
        val roman = MultilingualNlu.parse("YT kholo")
        assertTrue(roman is NluIntent.OpenApp)
        assertEquals("youtube", (roman as NluIntent.OpenApp).appQuery)

        val devanagari = MultilingualNlu.parse("यूट्यूब खोलो")
        assertTrue(devanagari is NluIntent.OpenApp)
        assertEquals("youtube", (devanagari as NluIntent.OpenApp).appQuery)
    }

    @Test
    fun `negations do not dispatch app launches`() {
        val hinglish = MultilingualNlu.parse("YouTube mat kholo")
        assertTrue(hinglish is NluIntent.NegatedAction)

        val bhojpuri = MultilingualNlu.parse("YouTube na kholi")
        assertTrue(bhojpuri is NluIntent.NegatedAction)

        val english = MultilingualNlu.parse("Don't open Chrome")
        assertTrue(english is NluIntent.NegatedAction)
    }

    @Test
    fun `quotes and translation requests never trigger device tools`() {
        val quoted = MultilingualNlu.parse("Translate 'open YouTube'")
        assertTrue(quoted is NluIntent.QuotedOrTranslation)

        val hindiMeaning = MultilingualNlu.parse("What does \"Torch on\" mean?")
        assertTrue(hindiMeaning is NluIntent.QuotedOrTranslation)
    }

    @Test
    fun `questions without command verbs stay QuestionOnly`() {
        val q = MultilingualNlu.parse("How does YouTube work?")
        assertTrue(q is NluIntent.QuestionOnly)

        val qHi = MultilingualNlu.parse("Kya main YouTube khol sakta hoon?")
        assertTrue(qHi is NluIntent.QuestionOnly)
    }

    @Test
    fun `interrupt tokens take highest priority`() {
        assertEquals(NluIntent.Interrupt, MultilingualNlu.parse("Ruko"))
        assertEquals(NluIntent.Interrupt, MultilingualNlu.parse("Stop!"))
        assertEquals(NluIntent.Interrupt, MultilingualNlu.parse("रुको"))
    }

    @Test
    fun `referent selection works when active and ignores stale or cleared list`() {
        val clearedIntent = MultilingualNlu.parse("dusra wala")
        assertTrue(clearedIntent !is NluIntent.SelectReferent)

        val now = 1_000_000L
        MultilingualNlu.setReferentList(listOf("Chrome", "YouTube", "Gmail"), nowMs = now)
        val selected = MultilingualNlu.parse("dusra wala", nowMs = now)
        assertTrue(selected is NluIntent.SelectReferent)
        assertEquals(1, (selected as NluIntent.SelectReferent).index)
        assertEquals("YouTube", selected.resolvedItem)

        // Expired after TTL (120s)
        assertTrue(MultilingualNlu.currentReferents(nowMs = now + 130_000L).isEmpty())
    }

    @Test
    fun `deterministic currency and gst math parser evaluates accurately`() {
        val intent = MultilingualNlu.parse("₹2,500 - 20% + 18% GST")
        assertTrue(intent is NluIntent.MathQuery)
        val result = MultilingualNlu.evaluateMath((intent as NluIntent.MathQuery).expression)
        assertNotNull(result)
        assertEquals(2360.0, result!!, 0.0001)
    }

    @Test
    fun `compound app plus action commands separate appQuery and actionQuery`() {
        val en = MultilingualNlu.parse("open YouTube play short video")
        assertTrue(en is NluIntent.OpenApp)
        val enOpen = en as NluIntent.OpenApp
        assertEquals("youtube", enOpen.appQuery)
        assertTrue(enOpen.actionQuery?.contains("short", ignoreCase = true) == true)

        val hi = MultilingualNlu.parse("YouTube par short video chalao")
        assertTrue(hi is NluIntent.OpenApp)
        val hiOpen = hi as NluIntent.OpenApp
        assertEquals("youtube", hiOpen.appQuery)
        assertTrue(hiOpen.actionQuery?.contains("short", ignoreCase = true) == true)
    }

    @Test
    fun `corrective negations resolve to final affirmative intent instead of blanket block`() {
        val waToYt = MultilingualNlu.parse("WhatsApp mat kholo, YouTube kholo")
        assertTrue("Expected OpenApp(youtube), got $waToYt", waToYt is NluIntent.OpenApp)
        assertEquals("youtube", (waToYt as NluIntent.OpenApp).appQuery)

        val enSwitch = MultilingualNlu.parse("Don't open WhatsApp, open Chrome")
        assertTrue("Expected OpenApp(chrome), got $enSwitch", enSwitch is NluIntent.OpenApp)
        assertEquals("chrome", (enSwitch as NluIntent.OpenApp).appQuery)

        val alarmCorrection = MultilingualNlu.extractCorrectiveAffirmativeClause("5 baje nahi 7 baje alarm lagao")
        assertEquals("7 baje alarm lagao", alarmCorrection)
        val alarmParsed = MultilingualNlu.parse("5 baje nahi 7 baje alarm lagao")
        assertTrue("Correction must not be blanket-blocked as NegatedAction: $alarmParsed", alarmParsed !is NluIntent.NegatedAction)
    }

    @Test
    fun `multi-step Play Store and YouTube navigation route to AppAutomation while questions stay QuestionOnly`() {
        val playProtect = MultilingualNlu.parse("Play Store jao aur setting mein jakar dekho ki Play Protect on hai ya nahin")
        assertTrue("Expected AppAutomation, got $playProtect", playProtect is NluIntent.AppAutomation)
        assertEquals("play store", (playProtect as NluIntent.AppAutomation).appQuery)

        val ytProfile = MultilingualNlu.parse("YouTube open karke uski profile per jao")
        assertTrue("Expected AppAutomation, got $ytProfile", ytProfile is NluIntent.AppAutomation)
        assertEquals("youtube", (ytProfile as NluIntent.AppAutomation).appQuery)

        val canOpenYt = MultilingualNlu.parse("YouTube khol sakte ho kya?")
        assertTrue("Expected QuestionOnly, got $canOpenYt", canOpenYt is NluIntent.QuestionOnly)

        val whatIsPlayProtect = MultilingualNlu.parse("Play Protect kya hota hai?")
        assertTrue("Expected QuestionOnly, got $whatIsPlayProtect", whatIsPlayProtect is NluIntent.QuestionOnly)
    }
}
