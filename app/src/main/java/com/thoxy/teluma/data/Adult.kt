package com.thoxy.teluma.data

import com.thoxy.teluma.App

/** Settings > Parental controls > hide adult groups: the groups and categories providers name so ("XXX", "Adults 18+"). */
object Adult {
    private val WORDS = Regex("(?<![\\p{L}\\d])(xxx|x-rated|(?<!young[ -])adults?(?! swim)|adultes?|adultos?|adulti|erwachsene|erotic|erotik|erotica|erotique|érotique|porn|porno|18\\s*\\+|\\+\\s*18|for adults|взрослы[ей]|للكبار)(?![\\p{L}\\d])", RegexOption.IGNORE_CASE)

    fun isAdult(group: String) = WORDS.containsMatchIn(group)

    var hidden: Boolean
        get() = App.prefs.b("hide_adult", false)
        set(v) = App.prefs.setB("hide_adult", v)

    fun hides(group: String) = hidden && isAdult(group)
}
