package com.thoxy.teluma.data

import android.net.Uri
import android.provider.DocumentsContract
import com.thoxy.teluma.App
import java.io.File

/**
 * Which logo a channel shows (Appearance > Logos, and the playlist's own "Logos priority"):
 * the playlist's (tvg-logo), the EPG's (XMLTV <channel><icon src>) or an image of the logos folder named after the channel.
 * The preferred source comes first, the others fill in, in the order playlist, EPG, folder.
 * Resolved once per playlist load, off the UI thread; drawing only reads [Channel.logo].
 */
object Logos {
    const val DEFAULT = 0
    const val PLAYLIST = 1
    const val EPG = 2
    const val FOLDER = 3

    private const val K_PRIO = "logo_prio"
    private const val K_DIR = "logos_dir"
    private const val K_FUZZY = "fuzzy_logos"

    /** Appearance > Logos > Logos priority (PLAYLIST, EPG or FOLDER) */
    var priority: Int
        get() = App.prefs.i(K_PRIO, PLAYLIST).let { if (it in PLAYLIST..FOLDER) it else PLAYLIST }
        set(v) = App.prefs.setI(K_PRIO, v)

    /** the playlist's override (DEFAULT = the one of Appearance > Logos) */
    fun playlistPriority(pl: Long) = App.prefs.plInt(pl, K_PRIO, DEFAULT)
    fun setPlaylistPriority(pl: Long, v: Int) = App.prefs.plPut(pl, K_PRIO, v)
    fun effectivePriority(pl: Long) = playlistPriority(pl).let { if (it in PLAYLIST..FOLDER) it else priority }

    /** logos folder: a file system path or the address of a folder picked in the system's document picker ("" = none) */
    var folder: String
        get() = App.prefs.sv(K_DIR).orEmpty()
        set(v) { App.prefs.setSv(K_DIR, v.ifBlank { null }); index = null }

    var fuzzy: Boolean
        get() = App.prefs.b(K_FUZZY, false)
        set(v) = App.prefs.setB(K_FUZZY, v)

    /** what the "Logos folder" row shows */
    fun folderLabel(): String = labelOf(folder)

    /** a path as it is; a picked folder as its path on its storage device */
    fun labelOf(f: String): String {
        if (f.isEmpty()) return ""
        if (!f.startsWith("content://")) return f
        // tree document id is "<volume>:<path>"; shown as the path, like the system picker names it
        val id = try { DocumentsContract.getTreeDocumentId(Uri.parse(f)) } catch (_: Throwable) { return f }
        return id.substringAfter(':').ifEmpty { id }
    }

    private val IMAGE = Regex("\\.(png|jpe?g|webp|gif|bmp)$", RegexOption.IGNORE_CASE)

    /** files of the folder: lowercased base name -> image address; kept until the folder changes */
    @Volatile private var index: Pair<String, Map<String, String>>? = null

    /** Forgets the listing of the folder (images added to it are seen at the next load). */
    fun refresh() { index = null }

    private fun folderIndex(): Map<String, String> {
        val dir = folder
        if (dir.isEmpty()) return emptyMap()
        index?.let { if (it.first == dir) return it.second }
        val out = HashMap<String, String>()
        try {
            if (dir.startsWith("content://")) {
                val tree = Uri.parse(dir)
                val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                App.app.contentResolver.query(kids, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(1) ?: continue
                        if (IMAGE.containsMatchIn(name)) out.putIfAbsent(base(name), DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)).toString())
                    }
                }
            } else {
                File(dir).listFiles()?.forEach { f -> if (f.isFile && IMAGE.containsMatchIn(f.name)) out.putIfAbsent(base(f.name), f.path) }
            }
        } catch (_: Throwable) {}
        index = dir to out
        return out
    }

    private fun base(file: String) = file.substringBeforeLast('.').trim().lowercase()

    /** Sets [Channel.logo] of every channel of playlist [pl]; [epg]: the logos of its guide ([Db.epgLogos]). */
    fun resolve(pl: Long, channels: List<Channel>, epg: Map<String, String>) {
        val prio = effectivePriority(pl)
        val files = folderIndex()
        val fuzzy = fuzzy
        // inexact matching: names compared without case, punctuation, country prefixes and quality tags ("FR: TF1 HD" = "tf1")
        val loose = if (fuzzy && files.isNotEmpty()) HashMap<String, String>().also { m -> for ((k, v) in files) m.putIfAbsent(Xmltv.norm(k), v) } else null
        val order = listOf(prio) + listOf(PLAYLIST, EPG, FOLDER).filter { it != prio }
        val own = Custom.logos(pl)
        for (c in channels) {
            // the image chosen for this channel (channel options)
            own[c.key]?.let { c.logo = it }
            if (own.containsKey(c.key)) continue
            var logo: String? = null
            for (src in order) {
                logo = when (src) {
                    PLAYLIST -> c.playlistLogo?.takeIf { it.isNotBlank() }
                    EPG -> if (c.epg.isEmpty()) null else epg[c.epg]
                    else -> if (files.isEmpty()) null else fromFolder(c, files, loose)
                }
                if (logo != null) break
            }
            c.logo = logo
        }
    }

    private fun fromFolder(c: Channel, files: Map<String, String>, loose: Map<String, String>?): String? {
        files[c.name.trim().lowercase()]?.let { return it }
        files[c.origName.trim().lowercase()]?.let { return it }
        if (c.epg.isNotEmpty()) files[c.epg]?.let { return it }
        if (loose == null) return null
        for (n in listOf(c.name, c.origName)) { val k = Xmltv.norm(n); if (k.isNotEmpty()) loose[k]?.let { return it } }
        return null
    }
}
