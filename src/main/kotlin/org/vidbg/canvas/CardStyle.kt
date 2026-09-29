package org.vidbg.canvas

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.vidbg.enrich.Storage
import org.vidbg.enrich.ValueKind
import java.awt.Color

/** Every color the canvas uses — each a light/dark pair, so it follows the IDE theme live. */
/** What the fill starts from: white in light themes; in dark ones a shade below the canvas, so a card reads as a deep well of its color. */
private const val CARD_LIGHT = 0xFFFFFF
private const val CARD_DARK = 0x16171A

/** How much of the border color goes into the fill: a light theme needs less for the same depth. */
private const val FILL_LIGHT = 0.10f
private const val FILL_DARK = 0.16f

/** How far a value's color moves from the accent toward the text color: black in light themes, white in dark. */
private const val VALUE_LIGHT = 0.25f
private const val VALUE_DARK = 0.35f

internal object CardStyle {
    val canvasBackground = color(0xF7F8FA, 0x1E1F22)
    val foreground: Color = JBColor.namedColor("Label.foreground", color(0x000000, 0xDFE1E5))
    val secondary: Color get() = UIUtil.getContextHelpForeground()
    val selection: Color get() = JBUI.CurrentTheme.Focus.focusColor()
    val divider = color(0xEBECF0, 0x393B40)
    /** Translucent focus blue behind a selected row (ARGB). */
    val rowSelection = JBColor(Color(0x2A3574F0, true), Color(0x33548AF7, true))
    val added = color(0x3E9E5C, 0x5FB865)
    val changed = color(0xE08855, 0xE5A33C)

    /**
     * Per [ValueKind], indexed by ordinal: the border gradient's start (top left) and end (bottom
     * right), the accent between them — the one color the card reads as, used for its text — and
     * the fill: the same gradient sunk into the card background, a tint in light themes and a
     * deep shade in dark ones, like the IDE's own icons (toned fill, bright outline).
     */
    private val palettes: Array<Palette> = Array(ValueKind.entries.size) { ordinal ->
        when (ValueKind.entries[ordinal]) {
            ValueKind.NUMBER -> palette(0x3574F0, 0x548AF7, 0x1FA7C1, 0x2FB6CF)
            ValueKind.BOOLEAN -> palette(0xE08855, 0xE5A06A, 0xD9A441, 0xE0B14F)
            ValueKind.TEXT -> palette(0x3E9E5C, 0x5FB865, 0x2E9E8F, 0x3DB5A5)
            ValueKind.NULL -> palette(0xA8ADBD, 0x5A5D63, 0xC9CCD6, 0x6F737A)
            ValueKind.OBJECT -> palette(0x8D6FD6, 0xA571E6, 0xC164C9, 0xD07BD5)
            ValueKind.ARRAY -> palette(0x5E6AD2, 0x7A86F0, 0x8D6FD6, 0xA571E6)
            ValueKind.OTHER -> palette(0x9AA0A6, 0x6F737A, 0xB8BCC2, 0x868A91)
        }
    }

    fun palette(kind: ValueKind): Palette = palettes[kind.ordinal]

    /** A global's warning red, a static field's yellow — whatever is one or points at one — else its value's kind. */
    fun palette(kind: ValueKind, storage: Storage): Palette = when (storage) {
        Storage.LOCAL -> palette(kind)
        Storage.STATIC -> static
        Storage.GLOBAL -> global
    }

    private val static = palette(0xC9A227, 0xE5C84B, 0xB8860B, 0xD4A93A)
    private val global = palette(0xD9434F, 0xEA5B67, 0xC2456B, 0xD9667F)

    /**
     * [value]: the accent pushed toward the theme's text color — the same hue, but the big value
     * text stays readable on the fill and stands apart from the small type label.
     */
    class Palette(val start: Color, val end: Color, val accent: Color, val value: Color, val fillStart: Color, val fillEnd: Color)

    private fun palette(startLight: Int, startDark: Int, endLight: Int, endDark: Int): Palette {
        val accentLight = mix(startLight, endLight, 0.5f)
        val accentDark = mix(startDark, endDark, 0.5f)
        return Palette(
            color(startLight, startDark),
            color(endLight, endDark),
            color(accentLight, accentDark),
            color(mix(accentLight, 0x000000, VALUE_LIGHT), mix(accentDark, 0xFFFFFF, VALUE_DARK)),
            color(mix(CARD_LIGHT, startLight, FILL_LIGHT), mix(CARD_DARK, startDark, FILL_DARK)),
            color(mix(CARD_LIGHT, endLight, FILL_LIGHT), mix(CARD_DARK, endDark, FILL_DARK)),
        )
    }

    /** Channel-wise blend of two RGB colors: [amount] of [b] into [a]. */
    private fun mix(a: Int, b: Int, amount: Float): Int {
        var result = 0
        for (shift in intArrayOf(16, 8, 0)) {
            val from = (a shr shift) and 0xFF
            val to = (b shr shift) and 0xFF
            result = result or ((from + (to - from) * amount + 0.5f).toInt() shl shift)
        }
        return result
    }

    private fun color(light: Int, dark: Int) = JBColor(Color(light), Color(dark))
}
