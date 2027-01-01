package com.fearmikey.camera.ui.camera

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The highlight behind the selected mode and zoom preset must stay readable in every system palette. */
class HighlightColorTest {

    @Test
    fun `colored palette keeps the pale highlight`() {
        val pale = Color(0xFFD3E3FD)
        val highlight = readableHighlight(pale, accent = Color(0xFFA8C7FA), content = Color(0xFF062E6F))
        assertEquals(pale, highlight)
    }

    @Test
    fun `monochrome palette falls back to the accent`() {
        // Android's dark monochrome scheme: white primary, near-black onPrimary, black onPrimaryContainer.
        val content = Color(0xFF1B1B1B)
        val highlight = readableHighlight(pale = Color.Black, accent = Color.White, content = content)
        assertEquals(Color.White, highlight)
        assertTrue(contrastRatio(highlight, content) >= 4.5f)
    }

    @Test
    fun `contrast ratio follows WCAG in both orders`() {
        assertEquals(21f, contrastRatio(Color.Black, Color.White), 0.01f)
        assertEquals(21f, contrastRatio(Color.White, Color.Black), 0.01f)
        assertEquals(1f, contrastRatio(Color.Red, Color.Red), 0.01f)
    }
}
