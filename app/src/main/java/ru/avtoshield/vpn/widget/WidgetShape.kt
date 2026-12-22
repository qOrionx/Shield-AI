package ru.avtoshield.vpn.widget

import ru.avtoshield.vpn.R

/** Layouts from the smallest to the largest: [width] and [height] in dp are the least room each of them needs. */
enum class WidgetShape(
    val width: Float, val height: Float, val layout: Int, val cells: Int = 0, val columns: Int = 1,
    val captions: Boolean = true, val narrow: Boolean = false
) {
    BUTTON(40f, 40f, R.layout.widget_button),
    STRIP(130f, 40f, R.layout.widget_strip, captions = false, narrow = true),
    STRIP_WIDE(240f, 40f, R.layout.widget_strip_wide, 2, 2, captions = false, narrow = true),
    SQUARE(100f, 110f, R.layout.widget_square, narrow = true),
    TOWER(100f, 215f, R.layout.widget_tower, 2, narrow = true),
    CARD(200f, 105f, R.layout.widget_card, 3, 3, captions = false),
    MEDIUM(200f, 140f, R.layout.widget_medium, 2, 2),
    MEDIUM_WIDE(270f, 140f, R.layout.widget_medium_wide, 3, 3),
    BIG(200f, 185f, R.layout.widget_big, 4, 2),
    BIG_WIDE(270f, 185f, R.layout.widget_big_wide, 6, 3),
    LARGE(210f, 255f, R.layout.widget_large, 6, 2);

    companion object {
        /** The same choice that Android makes: the largest of those that fit. */
        fun fitting(width: Float, height: Float) =
            entries.filter { it.width <= width + 1 && it.height <= height + 1 }.maxByOrNull { it.width * it.height } ?: BUTTON
    }
}
