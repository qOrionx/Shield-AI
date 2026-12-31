package ru.avtoshield.vpn.widget

import java.util.Locale

/** "🇸🇪 🎮 ⚡ ⭐ LTE 12" has its only distinctive part at the end, where it gets cut. Here it goes first: "🇸🇪 LTE 12", then "Швеция 🎮⚡⭐". */
data class ServerName(val short: String, val place: String) {
    companion object {
        private const val FLAG_A = 0x1F1E6
        private const val FLAG_Z = 0x1F1FF

        /** "Швеция" for people who do not care which of its servers it is; without a flag - the name itself. */
        fun land(label: String): String {
            val points = label.codePoints().toArray()
            val at = (0 until points.size - 1).firstOrNull { points[it] in FLAG_A..FLAG_Z && points[it + 1] in FLAG_A..FLAG_Z } ?: return of(label).short
            val country = "${'A' + (points[at] - FLAG_A)}${'A' + (points[at + 1] - FLAG_A)}"
            return Locale("", country).getDisplayCountry(Locale("ru")).takeIf { it != country } ?: of(label).short
        }

        fun of(label: String): ServerName {
            var country = ""
            val icons = StringBuilder()
            val words = StringBuilder()
            val points = label.codePoints().toArray()
            var i = 0
            while (i < points.size) {
                val c = points[i]
                val next = points.getOrNull(i + 1) ?: 0
                when {
                    c in FLAG_A..FLAG_Z && next in FLAG_A..FLAG_Z -> {
                        if (country.isEmpty()) country = "${'A' + (c - FLAG_A)}${'A' + (next - FLAG_A)}"
                        i++
                    }
                    // Parts of the previous picture: a joiner, a variant, a skin tone.
                    c == 0x200D || c == 0xFE0F || c in 0x1F3FB..0x1F3FF -> if (icons.isNotEmpty()) icons.appendCodePoint(c)
                    c >= 0x1F000 || c in 0x2300..0x23FF || c in 0x2600..0x27BF || c in 0x2B00..0x2BFF -> {
                        icons.appendCodePoint(c)
                        // Older symbols are drawn in colour only when asked to.
                        if (c < 0x1F000 && next != 0xFE0F) icons.appendCodePoint(0xFE0F)
                    }
                    else -> words.appendCodePoint(c)
                }
                i++
            }
            val text = words.toString().replace(Regex("\\s+"), " ").trim(' ', '|', '·', '-', '—', ',')
            val flag = if (country.isEmpty()) "" else String(Character.toChars(FLAG_A + (country[0] - 'A'))) + String(Character.toChars(FLAG_A + (country[1] - 'A')))
            val land = if (country.isEmpty()) "" else Locale("", country).getDisplayCountry(Locale("ru")).takeIf { it != country }.orEmpty()
            val short = listOf(flag, text.ifEmpty { land }).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { label.trim() }
            val place = listOf(land.takeIf { text.isNotEmpty() && !text.contains(it, true) }.orEmpty(), icons.toString())
            return ServerName(short, place.filter { it.isNotEmpty() }.joinToString("  "))
        }
    }
}
