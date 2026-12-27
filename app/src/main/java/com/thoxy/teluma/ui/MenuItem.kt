package com.thoxy.teluma.ui

class MenuItem(
    val label: String,
    val value: String? = null,
    val icon: Int = 0,
    val checked: Boolean? = null,
    val enabled: Boolean = true,
    val keepOpen: Boolean = false,
    /** on/off switch drawn on the right (null = no switch) */
    val switch: Boolean? = null,
    /** blue section header (not focusable); without a label, only the space between two cards */
    val header: Boolean = false,
    /** value kept on one line (ellipsized) instead of wrapping */
    val oneLine: Boolean = false,
    /** a disabled entry drawn as a greyed row (without it, a disabled label alone is a small note) */
    val row: Boolean = false,
    /** information row: not focusable, label and value in light grey */
    val info: Boolean = false,
    /** colour disc drawn in the radio slot instead of the ring (colour lists), a check on it for the current choice */
    val swatch: Int? = null,
    /** touch sheets: one of the large buttons above the rows ([QuickActions]), [short] the word under it */
    val quick: Boolean = false,
    val short: String? = null,
    val action: (() -> Unit)? = null,
)
