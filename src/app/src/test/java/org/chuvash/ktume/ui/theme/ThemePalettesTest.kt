package org.chuvash.ktume.ui.theme

import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import org.junit.Assert.assertTrue
import org.junit.Test

/** Тесты контрастности всех 7 палитр [KesjePalettes] по стандарту WCAG 2.1 AA (>= 4.5:1). */
class ThemePalettesTest {

    private fun linearize(channel: Float): Double {
        val c = channel.toDouble()
        return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun relativeLuminance(color: Color): Double =
        0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)

    private fun contrastRatio(fg: Color, bg: Color): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    @Test
    fun allPalettesMeetWcagContrast45() {
        val failures = mutableListOf<String>()
        for (palette in KesjePalettes.all) {
            val pairs = listOf(
                "keyText/keyBg" to (palette.keyText to palette.keyBg),
                "keyText/specialKeyBg" to (palette.keyText to palette.specialKeyBg),
                "hintText/keyBg" to (palette.hintText to palette.keyBg),
                "hintText/specialKeyBg" to (palette.hintText to palette.specialKeyBg),
                "accentText/accentBg" to (palette.accentText to palette.accentBg),
                "accentBg/boardBg" to (palette.accentBg to palette.boardBg)
            )
            for ((name, pair) in pairs) {
                val ratio = contrastRatio(pair.first, pair.second)
                if (ratio < 4.5) {
                    failures += "${palette.id} [$name]: contrast=${"%.2f".format(ratio)} (< 4.50)"
                }
            }
        }
        assertTrue(
            "WCAG 2.1 AA contrast failures:\n${failures.joinToString("\n")}",
            failures.isEmpty()
        )
    }
}
