package com.thoxy.teluma.player

import android.net.Uri
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.CueEncoder
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader

/** The readers of a transport stream's contents: [d]'s, and [TeletextReader] for the teletext that carries subtitles. */
@OptIn(UnstableApi::class)
class TeletextReaders(private val d: TsPayloadReader.Factory) : TsPayloadReader.Factory {
    override fun createInitialPayloadReaders() = d.createInitialPayloadReaders()
    override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? = d.createPayloadReader(streamType, esInfo)
        // private data Media3 makes nothing of
        ?: if (streamType == -1 || streamType == 0x06) TeletextPage.of(esInfo.descriptorBytes).ifEmpty { null }?.let { TeletextReader(it) } else null
}

/**
 * Teletext subtitles as text tracks, one for each page: turned into ExoPlayer's own cues while the stream is read, so
 * a track that is not chosen costs a few bytes when its page changes, and one that is shows at once.
 */
@OptIn(UnstableApi::class)
internal class TeletextReader(private val pages: List<TeletextPage>) : TsPayloadReader {
    private lateinit var clock: TimestampAdjuster
    private val outputs = ArrayList<TrackOutput>()
    private val encoder = CueEncoder()
    private val sample = ParsableByteArray()
    private val text = TeletextStream(pages) { page, timeUs, lines ->
        val bytes = encoder.encode(cue(lines)?.let { listOf(it) } ?: emptyList(), LONGEST_US)
        sample.reset(bytes)
        outputs[page].sampleData(sample, bytes.size)
        outputs[page].sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, bytes.size, 0, null)
    }

    /** the PES packet being put together */
    private var buf = ByteArray(2_048)
    private var have = 0
    private var reading = false

    override fun init(timestampAdjuster: TimestampAdjuster, extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        clock = timestampAdjuster
        for (p in pages) {
            idGenerator.generateNewId()
            outputs += extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_TEXT).apply {
                format(Format.Builder().setId(idGenerator.formatId).setContainerMimeType(MimeTypes.VIDEO_MP2T)
                    .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).setCodecs("application/x-teletext").setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE)
                    .setLanguage(p.language).setLabel(if (p.number == TeletextPage.ANY) "Teletext" else "Teletext %x".format(p.number))
                    .setRoleFlags(if (p.sdh) C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND else C.ROLE_FLAG_SUBTITLE).build())
            }
        }
    }

    override fun seek() { reading = false; have = 0; text.reset() }

    override fun consume(data: ParsableByteArray, flags: Int) {
        if (flags and TsPayloadReader.FLAG_PAYLOAD_UNIT_START_INDICATOR != 0) { reading = true; have = 0 }
        if (!reading) return
        val n = data.bytesLeft()
        if (have + n > buf.size) buf = buf.copyOf(maxOf(have + n, minOf(buf.size * 2, 70_000)))
        data.readBytes(buf, have, n)
        have += n
        if (have < 9) return
        val length = 6 + (buf[4].toInt() and 0xFF shl 8 or (buf[5].toInt() and 0xFF))
        if (have < length) return
        reading = false
        packet(length)
    }

    private fun packet(length: Int) {
        fun at(i: Int) = buf[i].toInt() and 0xFF
        // private stream 1, and the time it is shown at
        if (at(0) != 0 || at(1) != 0 || at(2) != 1 || at(3) != 0xBD) return
        val body = 9 + at(8)
        if (body >= length) return
        val pts = if (at(7) and 0x80 != 0 && at(8) >= 5)
            (at(9) shr 1 and 7).toLong() shl 30 or (at(10).toLong() shl 22) or ((at(11) shr 1).toLong() shl 15) or (at(12).toLong() shl 7) or (at(13) shr 1).toLong() else -1L
        // before the first picture or sound nothing says where the stream's times start
        val offset = clock.timestampOffsetUs; val last = clock.lastAdjustedTimestampUs
        if (offset == C.TIME_UNSET || last == C.TIME_UNSET) return
        text.payload(buf, body, length, teletextTimeUs(pts, offset, last))
    }

    /** the rows together, at the bottom, or in the upper half when the page puts them there */
    private fun cue(lines: List<TeletextLine>): Cue? {
        if (lines.isEmpty()) return null
        val s = SpannableString(lines.joinToString("\n") { it.text })
        var i = 0
        for (l in lines) {
            for (r in l.runs) { if (r.color != TeletextLine.WHITE) s.setSpan(ForegroundColorSpan(0xFF000000.toInt() or r.color), i, i + r.text.length, 0); i += r.text.length }
            i++
        }
        return Cue.Builder().setText(s).apply { if (lines.last().row <= 12) setLine(lines.first().row / 25f, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_START) }.build()
    }

    private companion object {
        /** a page never cleared (the stream lost its teletext) does not stay for ever */
        const val LONGEST_US = 30_000_000L
    }
}

/**
 * The time of a teletext packet stamped [pts] (90 kHz, -1: not stamped) on the player's clock, which is [offsetUs] from
 * the stream's and was at [lastUs] with the last picture or sound. The clock is only read here: it is started by the first
 * stamp it is given and follows the last one, and some broadcasters stamp their teletext with a time of its own (then:
 * the time of the pictures around it).
 */
internal fun teletextTimeUs(pts: Long, offsetUs: Long, lastUs: Long): Long {
    if (pts < 0) return lastUs
    val turn = (1L shl 33) * 100 / 9
    val t = pts * 100 / 9 + offsetUs
    // (the stamps start again from 0 every 26 hours)
    val near = t + Math.floorDiv(lastUs - t + turn / 2, turn) * turn
    return if (near - lastUs in -10_000_000L..10_000_000L) near else lastUs
}

/** The extractors of [d], the one of transport streams reading teletext too. */
@OptIn(UnstableApi::class)
class TeletextExtractors(private val d: ExtractorsFactory, /** a TsExtractor as [d] makes them */ private val ts: (parsers: SubtitleParser.Factory, flags: Int) -> TsExtractor) : ExtractorsFactory {
    private var parsers: SubtitleParser.Factory = androidx.media3.extractor.text.DefaultSubtitleParserFactory()
    private var raw = 0

    private fun swapped(l: Array<Extractor>): Array<Extractor> { for (i in l.indices) if (l[i] is TsExtractor) l[i] = ts(parsers, raw); return l }
    override fun createExtractors(): Array<Extractor> = swapped(d.createExtractors())
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> = swapped(d.createExtractors(uri, responseHeaders))
    override fun setSubtitleParserFactory(f: SubtitleParser.Factory): ExtractorsFactory { parsers = f; d.setSubtitleParserFactory(f); return this }
    @Deprecated("as in Media3")
    @Suppress("DEPRECATION")
    override fun experimentalSetTextTrackTranscodingEnabled(on: Boolean): ExtractorsFactory { raw = if (on) 0 else TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA; d.experimentalSetTextTrackTranscodingEnabled(on); return this }
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecs: Int): ExtractorsFactory { d.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs); return this }
    override fun setParseHagcMetadata(on: Boolean): ExtractorsFactory { d.setParseHagcMetadata(on); return this }
}

/**
 * The transport stream reader of an HLS segment, as Media3's DefaultHlsExtractorFactory makes it ([readerFlags]: what it is
 * told) but with teletext: that factory has no place to give readers of one's own.
 */
@OptIn(UnstableApi::class)
internal fun hlsTsExtractor(readerFlags: Int, format: Format, captions: List<Format>?, clock: TimestampAdjuster, parsers: SubtitleParser.Factory?): TsExtractor {
    var f = readerFlags or DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM
    // the playlist says which closed captions there are; else one track of them is offered
    if (captions != null) f = f or DefaultTsPayloadReaderFactory.FLAG_OVERRIDE_CAPTION_DESCRIPTORS
    val named = format.codecs
    if (!named.isNullOrEmpty()) {
        if (!MimeTypes.containsCodecsCorrespondingToMimeType(named, MimeTypes.AUDIO_AAC)) f = f or DefaultTsPayloadReaderFactory.FLAG_IGNORE_AAC_STREAM
        if (!MimeTypes.containsCodecsCorrespondingToMimeType(named, MimeTypes.VIDEO_H264)) f = f or DefaultTsPayloadReaderFactory.FLAG_IGNORE_H264_STREAM
    }
    return TsExtractor(TsExtractor.MODE_HLS, if (parsers == null) TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA else 0, parsers ?: SubtitleParser.Factory.UNSUPPORTED, clock,
        TeletextReaders(DefaultTsPayloadReaderFactory(f, captions ?: listOf(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_CEA608).build()))),
        TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES)
}
