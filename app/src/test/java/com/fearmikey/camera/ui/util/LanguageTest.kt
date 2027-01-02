package com.fearmikey.camera.ui.util

import com.fearmikey.camera.ui.camera.formatZoom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class LanguageTest {
    @Test
    fun findsTheLanguageOfATag() {
        Language.entries.forEach { assertEquals(it, Language.of(it.tag)) }
        assertEquals(Language.GERMAN, Language.of("de-AT"))
        assertEquals(Language.CHINESE_SIMPLIFIED, Language.of("zh-Hans-CN"))
        assertEquals(Language.ARABIC, Language.of("ar,en-US"))
        assertEquals("Java's old code", Language.HEBREW, Language.of("iw"))
    }

    @Test
    fun noneMeansFollowSystem() {
        assertNull(Language.of(""))
        assertNull(Language.of("sv-SE"))
    }

    @Test
    fun zoomLabelsUseTheLanguagesNumbers() {
        assertEquals(listOf(".6", "1x", "2.5x"), listOf(0.6f, 1f, 2.5f).map { formatZoom(it, Locale.US) })
        assertEquals(listOf(",6", "1x", "2,5x"), listOf(0.6f, 1f, 2.5f).map { formatZoom(it, Locale.GERMANY) })
        assertEquals("2.5x", formatZoom(2.5f, Locale.forLanguageTag("ar-EG")))
    }
}
