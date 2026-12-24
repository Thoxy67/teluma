package com.thoxy.teluma.data

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The names of a country's team in the languages guides are written in: the feed says "Germany" where a French guide
 * says "Allemagne". They come from the names of countries every Android knows; the few teams that are no country of
 * their own are written here.
 */
object Nations {
    private val LANGUAGES = listOf("en", "fr", "es", "it", "de", "pt", "nl", "pl", "ro", "tr", "el", "ru", "uk", "ar", "sr", "hr", "cs", "hu", "sv", "da", "nb")
    private val HOME_NATIONS = mapOf(
        "england" to listOf("Angleterre", "Inglaterra", "Inghilterra", "Engeland", "Anglia", "İngiltere", "Αγγλία", "Англия", "Англія", "إنجلترا", "انجلترا"),
        "scotland" to listOf("Écosse", "Escocia", "Scozia", "Schottland", "Escócia", "Schotland", "Szkocja", "Scoția", "İskoçya", "Σκωτία", "Шотландия", "اسكتلندا"),
        "wales" to listOf("Pays de Galles", "Galles", "Gales", "País de Gales", "Walia", "Țara Galilor", "Galler", "Ουαλία", "Уэльс", "ويلز"),
        "northern ireland" to listOf("Irlande du Nord", "Irlanda del Norte", "Irlanda del Nord", "Nordirland", "Irlanda do Norte", "Noord-Ierland", "Irlandia Północna", "Северная Ирландия"),
    )
    /** what the feed calls otherwise than the lists of countries */
    private val OTHERWISE = mapOf("usa" to "US", "united states" to "US", "ivory coast" to "CI", "czechia" to "CZ", "czech republic" to "CZ", "turkiye" to "TR", "turkey" to "TR",
        "south korea" to "KR", "north korea" to "KP", "ireland" to "IE", "republic of ireland" to "IE", "bosnia herzegovina" to "BA", "congo dr" to "CD", "dr congo" to "CD",
        "north macedonia" to "MK", "cape verde" to "CV", "china pr" to "CN", "china" to "CN")

    private val codes: Map<String, String> by lazy {
        val m = HashMap<String, String>()
        for (c in Locale.getISOCountries()) m[key(Locale.Builder().setRegion(c).build().getDisplayCountry(Locale.ENGLISH))] = c
        m.putAll(OTHERWISE); m
    }
    private val cache = ConcurrentHashMap<String, List<String>>()

    private fun key(name: String) = SportDetect.fold(name).trim()

    private val FEW = listOf("en", "fr", "es", "it", "de", "pt")

    /** The other names of the team the feed calls [name], in the most usual languages alone with [few]; empty when it is no country's. */
    fun names(name: String, few: Boolean = false): List<String> = cache.getOrPut(if (few) "$name|" else name) {
        val k = key(name)
        HOME_NATIONS[k] ?: codes[k]?.let { c ->
            ((if (few) FEW else LANGUAGES).map { Locale.forLanguageTag(it) } + Locale.getDefault()).map { Locale.Builder().setRegion(c).build().getDisplayCountry(it) }.filter { it.length > 2 }.distinct()
        }.orEmpty()
    }
}
