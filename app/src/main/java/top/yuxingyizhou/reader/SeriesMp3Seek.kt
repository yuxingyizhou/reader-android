@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package top.yuxingyizhou.reader

import androidx.media3.extractor.MpegAudioUtil
import androidx.media3.extractor.mp3.Mp3Extractor
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

private const val SAMPLE_BYTES = 16 * 1024

internal fun seriesMp3Flags(api: SeriesApi, asset: SeriesAsset, file: File?): Int {
    val estimate = try {
        if (file == null) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            hasConstantMp3Rate(asset.bytes) { offset, count ->
                val call = api.range(asset, offset, offset + count - 1)
                call.timeout().deadlineNanoTime(deadline)
                api.rangedResponse(call, asset, offset, offset + count - 1)
                    .use { response -> checkNotNull(response.body).bytes() }
            }
        } else {
            RandomAccessFile(file, "r").use { input ->
                hasConstantMp3Rate(input.length()) { offset, count ->
                    ByteArray(count).also { input.seek(offset); input.readFully(it) }
                }
            }
        }
    } catch (_: IOException) {
        false
    }
    return if (estimate) Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING
        else Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING
}

internal fun hasConstantMp3Rate(length: Long, read: (Long, Int) -> ByteArray): Boolean {
    if (length < 10) return false
    val header = read(0, minOf(length, SAMPLE_BYTES.toLong()).toInt())
    if (header.size < 10) return false
    val start = if (header[0] == 73.toByte() && header[1] == 68.toByte() && header[2] == 51.toByte()) {
        if ((6..9).any { (header[it].toInt() and 0x80) != 0 }) return false
        var size = 0L
        for (index in 6..9) size = (size shl 7) or (header[index].toInt() and 0x7f).toLong()
        val footer = if (header[3] == 4.toByte() && header[5].toInt() and 0x10 != 0) 10 else 0
        size + 10 + footer
    } else 0L
    if (start >= length) return false
    val first = if (start == 0L) header else read(start, minOf(SAMPLE_BYTES.toLong(), length - start).toInt())
    val firstHeader = MpegAudioUtil.Header()
    if (!decodeHeader(first, 0, firstHeader) || firstHeader.mimeType != "audio/mpeg") return false
    val firstFrame = first.copyOfRange(0, minOf(first.size, firstHeader.frameSize)).decodeToString()
    if (listOf("Xing", "Info", "VBRI").any(firstFrame::contains)) return false
    val expected = firstHeader.bitrate
    if (!matchesRate(first, 0, expected)) return false
    val payload = length - start
    if (payload <= SAMPLE_BYTES) return true
    return listOf(start + payload / 3, start + payload * 2 / 3, (length - SAMPLE_BYTES).coerceAtLeast(start))
        .distinct().all { offset ->
            val sample = read(offset, minOf(SAMPLE_BYTES.toLong(), length - offset).toInt())
            (0 until minOf(sample.size, 2048)).any { align -> matchesRate(sample, align, expected) }
        }
}

private fun matchesRate(bytes: ByteArray, offset: Int, expected: Int): Boolean {
    val header = MpegAudioUtil.Header()
    var cursor = offset
    var frames = 0
    while (decodeHeader(bytes, cursor, header) && header.mimeType == "audio/mpeg") {
        if (header.bitrate != expected) return false
        cursor += header.frameSize
        frames++
    }
    return frames >= 10 && bytes.size - cursor < 2048
}

private fun decodeHeader(bytes: ByteArray, offset: Int, header: MpegAudioUtil.Header): Boolean {
    if (offset < 0 || offset + 4 > bytes.size || bytes[offset] != 0xff.toByte()) return false
    var value = 0
    for (index in offset until offset + 4) value = (value shl 8) or (bytes[index].toInt() and 0xff)
    return header.setForHeaderData(value)
}
