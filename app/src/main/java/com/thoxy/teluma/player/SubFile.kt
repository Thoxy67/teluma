package com.thoxy.teluma.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser

/** A subtitle file of the device, by the ending of its name. */
@OptIn(UnstableApi::class)
internal object SubFile {
    fun mime(path: String): String = when (path.substringAfterLast('.').lowercase()) {
        "ass", "ssa" -> MimeTypes.TEXT_SSA; "vtt" -> MimeTypes.TEXT_VTT; "ttml", "dfxp" -> MimeTypes.APPLICATION_TTML; else -> MimeTypes.APPLICATION_SUBRIP
    }

    /** When someone talks (ms), as the file says: the cues that only name a noise or music are left out. Reads the file. */
    fun times(path: String): List<LongRange> {
        val f = java.io.File(path)
        if (f.length() > 8 shl 20) return emptyList()
        val b = f.readBytes()
        val found = ArrayList<CuesWithTiming>()
        DefaultSubtitleParserFactory().create(Format.Builder().setSampleMimeType(mime(path)).build()).parse(b, 0, b.size, SubtitleParser.OutputOptions.allCues()) { found += it }
        found.sortBy { it.startTimeUs }
        return found.mapIndexedNotNull { i, c ->
            if (c.startTimeUs == C.TIME_UNSET || c.cues.none { q -> q.text?.let { SdhFilter.strip(it) } != null }) return@mapIndexedNotNull null
            // no end of its own: until the next one, a few seconds at most
            val end = if (c.durationUs != C.TIME_UNSET) c.startTimeUs + c.durationUs else minOf(found.getOrNull(i + 1)?.startTimeUs ?: Long.MAX_VALUE, c.startTimeUs + 5_000_000)
            c.startTimeUs / 1000..end / 1000
        }
    }
}
