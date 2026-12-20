package dev.buyolitsez.b2player

import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp3.Mp3Extractor
import java.nio.ByteBuffer
import java.nio.ByteOrder

// Monkey's Audio (.ape) playback: Media3 has no APE extractor, and the FFmpeg extension has no APE decoder.
// The extractor cuts the file into frames as FFmpeg's APE demuxer does, the decoder hands them to FFmpeg's
// APE decoder, built alone (jni/build-ffmpeg.sh, jni/ape.c).

private const val MIME = "audio/x-ape"

/** The default extractors and the APE one. */
@UnstableApi
val extractorsFactory = object : ExtractorsFactory {
    val default = DefaultExtractorsFactory()
    override fun createExtractors() = default.createExtractors().map(::fixedLength).toTypedArray() + ApeExtractor()
    override fun createExtractors(uri: android.net.Uri, responseHeaders: Map<String, List<String>>) =
        default.createExtractors(uri, responseHeaders).map(::fixedLength).toTypedArray() + ApeExtractor()
}

/**
 * An MP3 without a Xing header gets its length from the file size, and a few ms less once read to the end (the tag
 * there is not audio). With the track repeated, the next round is loaded ahead and says the first length again, and the
 * player started over, both lengths in turn: 70 % of a core for hours, the notification redrawn 5 times a second,
 * and the sound stuck at the end of the track (the night of 18.12). The first length is kept.
 */
@UnstableApi
private fun fixedLength(e: Extractor): Extractor = if (e !is Mp3Extractor) e else object : Extractor by e {
    override fun init(output: ExtractorOutput) = e.init(object : ForwardingExtractorOutput(output) {
        private var known = false
        override fun seekMap(seekMap: SeekMap) { if (!known) { known = true; super.seekMap(seekMap) } }
    })
}

/** APE files of version 3.98 and later (Monkey's Audio since 2004). */
@UnstableApi
class ApeExtractor : Extractor {
    private lateinit var output: ExtractorOutput
    private lateinit var track: TrackOutput
    // Per frame, as FFmpeg reads it: where it starts (rounded down to 4 bytes), its size, and the bytes to skip.
    private var pos = LongArray(0)
    private var size = IntArray(0)
    private var skip = IntArray(0)
    private var blocksPerFrame = 0
    private var finalBlocks = 0
    private var sampleRate = 0
    private var next = -1  // the frame to read; -1 before the header
    private var frame = ByteArray(0)  // the last frame read: frames overlap by a few bytes
    private var frameEnd = -1L

    override fun sniff(input: ExtractorInput): Boolean {
        val h = ByteArray(6)
        input.peekFully(h, 0, 6)
        return String(h, 0, 4, Charsets.ISO_8859_1) == "MAC " && (h[4].toInt() and 0xFF or (h[5].toInt() and 0xFF shl 8)) >= 3980
    }

    override fun init(output: ExtractorOutput) {
        this.output = output
        track = output.track(0, C.TRACK_TYPE_AUDIO)
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (next < 0) readHeader(input)
        if (next >= pos.size) return Extractor.RESULT_END_OF_INPUT
        val i = next
        // The 8 bytes FFmpeg's demuxer puts before a frame: its blocks (samples per channel) and the bytes to skip.
        val packet = ByteArray(8 + size[i])
        val head = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        head.putInt(if (i == pos.size - 1) finalBlocks else blocksPerFrame).putInt(skip[i])
        var have = 0
        if (frameEnd > pos[i]) {  // the start of this frame was read with the last one
            have = (frameEnd - pos[i]).toInt()
            System.arraycopy(frame, frame.size - have, packet, 8, have)
        } else input.skipFully((pos[i] - input.position).toInt())
        while (have < size[i]) {  // the last frame may be cut short by the end of the file
            val n = input.read(packet, 8 + have, size[i] - have)
            if (n == C.RESULT_END_OF_INPUT) break
            have += n
        }
        frame = packet.copyOf(8 + have)
        frameEnd = pos[i] + have
        track.sampleData(ParsableByteArray(frame), frame.size)
        track.sampleMetadata(timeUs(i), C.BUFFER_FLAG_KEY_FRAME, frame.size, 0, null)
        next++
        return Extractor.RESULT_CONTINUE
    }

    private fun readHeader(input: ExtractorInput) {
        val d = ParsableByteArray(52)
        input.readFully(d.data, 0, 52)
        d.skipBytes(4)
        val version = d.readLittleEndianUnsignedShort()
        if (version < 3980) throw ParserException.createForUnsupportedContainerFeature("APE version $version")
        d.skipBytes(2)
        val descriptor = d.readLittleEndianInt()
        val headerLength = d.readLittleEndianInt()
        val seekTableLength = d.readLittleEndianInt()
        val wavHeaderLength = d.readLittleEndianInt()
        d.skipBytes(8)
        val wavTailLength = d.readLittleEndianInt()
        input.skipFully(descriptor - 52)
        val h = ParsableByteArray(headerLength)
        input.readFully(h.data, 0, headerLength)
        val compression = h.readLittleEndianUnsignedShort()
        val flags = h.readLittleEndianUnsignedShort()
        blocksPerFrame = h.readLittleEndianInt()
        finalBlocks = h.readLittleEndianInt()
        val frames = h.readLittleEndianInt()
        val bits = h.readLittleEndianUnsignedShort()
        val channels = h.readLittleEndianUnsignedShort()
        sampleRate = h.readLittleEndianInt()
        if (frames <= 0 || seekTableLength / 4 < frames) throw ParserException.createForMalformedContainer("APE seek table", null)
        val table = ParsableByteArray(seekTableLength)
        input.readFully(table.data, 0, seekTableLength)
        // As in FFmpeg's ape_read_header: a frame starts at its seek table entry, the last one ends with the file.
        val start = LongArray(frames) { table.readLittleEndianUnsignedInt() }
        start[0] = (descriptor + headerLength + seekTableLength + wavHeaderLength).toLong()
        pos = LongArray(frames); size = IntArray(frames); skip = IntArray(frames)
        for (i in 0 until frames) {
            skip[i] = ((start[i] - start[0]) and 3).toInt()
            pos[i] = start[i] - skip[i]
            val end = if (i < frames - 1) start[i + 1]
            else if (input.length != C.LENGTH_UNSET.toLong()) start[i] + ((input.length - start[i] - wavTailLength) and 3L.inv())
            else start[i] + finalBlocks * 8L
            size[i] = ((end - pos[i] + 3) and 3L.inv()).toInt()
        }
        val extradata = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(version.toShort()).putShort(compression.toShort()).putShort(flags.toShort()).array()
        track.format(
            Format.Builder().setSampleMimeType(MIME).setSampleRate(sampleRate).setChannelCount(channels)
                .setMaxInputSize(8 + size.max()).setInitializationData(listOf(extradata, byteArrayOf(bits.toByte()))).build()
        )
        output.endTracks()
        val durationUs = timeUs(frames - 1) + Util.scaleLargeTimestamp(finalBlocks.toLong(), C.MICROS_PER_SECOND, sampleRate.toLong())
        output.seekMap(object : SeekMap {
            override fun isSeekable() = true
            override fun getDurationUs() = durationUs
            override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
                val i = (Util.scaleLargeTimestamp(timeUs, sampleRate.toLong(), C.MICROS_PER_SECOND) / blocksPerFrame)
                    .toInt().coerceIn(0, frames - 1)
                val point = SeekPoint(timeUs(i), pos[i])
                return if (i == frames - 1) SeekMap.SeekPoints(point) else SeekMap.SeekPoints(point, SeekPoint(timeUs(i + 1), pos[i + 1]))
            }
        })
        next = 0
    }

    private fun timeUs(frame: Int) = Util.scaleLargeTimestamp(frame.toLong() * blocksPerFrame, C.MICROS_PER_SECOND, sampleRate.toLong())

    override fun seek(position: Long, timeUs: Long) {
        if (pos.isNotEmpty()) next = pos.binarySearch(position).coerceAtLeast(0)  // 0 for the start of the file
        frameEnd = -1
    }

    override fun release() {}
}

@UnstableApi
class ApeDecoder(format: Format) : SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, DecoderException>(
    // Only the counts matter: SimpleDecoder fills the arrays with createInputBuffer and createOutputBuffer.
    Array(4) { DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED) }, Array(4) { SimpleDecoderOutputBuffer {} },
) {
    val channels = format.channelCount
    val sampleRate = format.sampleRate
    private var handle = open(format.initializationData[0], sampleRate, channels, format.initializationData[1][0].toInt())

    init {
        if (handle == 0L) throw DecoderException("Can't open the APE decoder")
        setInitialInputBufferSize(format.maxInputSize)
    }

    override fun getName() = "ffmpeg-ape"
    override fun createInputBuffer() = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    override fun createOutputBuffer() = SimpleDecoderOutputBuffer(::releaseOutputBuffer)
    override fun createUnexpectedDecodeException(error: Throwable) = DecoderException("APE decoding failed", error)

    override fun decode(input: DecoderInputBuffer, output: SimpleDecoderOutputBuffer, reset: Boolean): DecoderException? {
        if (reset) flush(handle)
        val data = input.data!!
        val blocks = data.order(ByteOrder.LITTLE_ENDIAN).getInt(0)
        val out = output.init(input.timeUs, blocks * channels * 4)
        val n = decode(handle, data, data.limit(), out)
        if (n < 0) return DecoderException("APE frame not decoded")
        out.position(0)
        out.limit(n)
        return null
    }

    override fun release() {
        super.release()
        close(handle)
        handle = 0
    }

    companion object {
        val available by lazy { runCatching { System.loadLibrary("ape") }.isSuccess }

        @JvmStatic private external fun open(extradata: ByteArray, sampleRate: Int, channels: Int, bits: Int): Long
        @JvmStatic private external fun decode(handle: Long, input: ByteBuffer, size: Int, output: ByteBuffer): Int
        @JvmStatic private external fun flush(handle: Long)
        @JvmStatic private external fun close(handle: Long)
    }
}

@UnstableApi
class ApeRenderer(handler: Handler?, listener: AudioRendererEventListener?, sink: AudioSink) :
    DecoderAudioRenderer<ApeDecoder>(handler, listener, sink) {
    override fun getName() = "ApeRenderer"
    override fun supportsFormatInternal(format: Format) = when {
        format.sampleMimeType != MIME -> C.FORMAT_UNSUPPORTED_TYPE
        !ApeDecoder.available -> C.FORMAT_UNSUPPORTED_SUBTYPE
        else -> C.FORMAT_HANDLED
    }
    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?) = ApeDecoder(format)
    override fun getOutputFormat(decoder: ApeDecoder): Format = Util.getPcmFormat(C.ENCODING_PCM_FLOAT, decoder.channels, decoder.sampleRate)
}
