package com.collector.videoeditor.engine

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Post-processes a finalized MP4 file (where `moov` sits at the end after `mdat`) in < 10ms:
 * 1. Converts ISO-BMFF `ctts` version 1 (signed negative composition offsets emitted by Media3 Mp4Muxer)
 *    into universally compatible `ctts` version 0 (unsigned non-negative offsets) paired with a standard
 *    `edts/elst` `media_time` shift — matching FFmpeg, Apple QuickTime, and Samsung Galaxy Gallery's
 *    native MP4 parser expectations!
 * 2. Normalizes empty `mdhd` language (`0x0000`) to ISO-639-2 `"und"` (`0x55C4`).
 *
 * Because `mdat` precedes `moov`, zero media bytes are moved and all `stco`/`co64` chunk offsets stay untouched.
 */
internal object Mp4PostProcessor {
    private const val TAG = "Mp4PostProcessor"
    private const val ISO_LANG_UND = 0x55C4

    fun normalizeMoovForUniversalCompatibility(mp4File: File): Boolean {
        return try {
            RandomAccessFile(mp4File, "rw").use { raf ->
                val fileLen = raf.length()
                val moovLoc = findTopLevelBox(raf, fileLen, "moov") ?: return false
                val moovStart = moovLoc.first
                val moovEnd = moovLoc.second
                // Only safe to rewrite in-place without adjusting stco/co64 when moov is at the end of the file!
                if (moovEnd != fileLen) {
                    Log.w(TAG, "Skipping moov normalization: moov not at EOF ($moovEnd != $fileLen)")
                    return false
                }
                val moovLen = (moovEnd - moovStart).toInt()
                if (moovLen <= 8 || moovLen > 64 * 1024 * 1024) return false

                val moovBytes = ByteArray(moovLen)
                raf.seek(moovStart)
                raf.readFully(moovBytes)

                val rebuilt = rebuildMoov(moovBytes) ?: return false
                raf.seek(moovStart)
                raf.write(rebuilt)
                raf.setLength(moovStart + rebuilt.size)
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "MP4 moov normalization skipped: ${e.message}")
            false
        }
    }

    internal fun rebuildMoov(moovBox: ByteArray): ByteArray? {
        val headerLen = boxHeaderSize(moovBox, 0)
        val children = parseChildBoxes(moovBox, headerLen, moovBox.size)
        val mvhd = children.firstOrNull { it.type == "mvhd" } ?: return null
        val mvhdTimescale = readMvhdTimescale(mvhd.data)
        if (mvhdTimescale <= 0L) return null

        var changed = false
        val out = ByteArrayOutputStream(moovBox.size + 128)
        for (child in children) {
            if (child.type == "trak") {
                val updatedTrak = normalizeTrak(child.data, mvhdTimescale)
                if (updatedTrak != null) {
                    out.write(updatedTrak)
                    changed = true
                } else {
                    out.write(child.data)
                }
            } else {
                out.write(child.data)
            }
        }
        if (!changed) return null
        return wrapBox("moov", out.toByteArray())
    }

    private fun normalizeTrak(trakBox: ByteArray, mvhdTimescale: Long): ByteArray? {
        val hdrLen = boxHeaderSize(trakBox, 0)
        val children = parseChildBoxes(trakBox, hdrLen, trakBox.size)
        val mdia = children.firstOrNull { it.type == "mdia" } ?: return null

        val mdiaResult = normalizeMdia(mdia.data) ?: return null
        val (newMdia, cttsShiftTicks, mdiaTimescale, mdiaDuration) = mdiaResult

        // Reassemble trak: preserve tkhd, update/insert edts if cttsShiftTicks > 0, replace mdia
        val out = ByteArrayOutputStream(trakBox.size + 64)
        var wroteEdts = false
        for (child in children) {
            when (child.type) {
                "edts" -> {
                    if (cttsShiftTicks > 0L) {
                        out.write(buildUpdatedEdts(child.data, cttsShiftTicks, mdiaTimescale, mdiaDuration, mvhdTimescale))
                    } else {
                        out.write(child.data)
                    }
                    wroteEdts = true
                }
                "mdia" -> {
                    if (!wroteEdts && cttsShiftTicks > 0L) {
                        out.write(buildNewEdts(cttsShiftTicks, mdiaTimescale, mdiaDuration, mvhdTimescale))
                        wroteEdts = true
                    }
                    out.write(newMdia)
                }
                else -> out.write(child.data)
            }
        }
        return wrapBox("trak", out.toByteArray())
    }

    private data class MdiaNormalizationResult(
        val newMdiaBox: ByteArray,
        val cttsShiftTicks: Long,
        val mdiaTimescale: Long,
        val mdiaDuration: Long
    )

    private fun normalizeMdia(mdiaBox: ByteArray): MdiaNormalizationResult? {
        val hdrLen = boxHeaderSize(mdiaBox, 0)
        val children = parseChildBoxes(mdiaBox, hdrLen, mdiaBox.size)
        val mdhd = children.firstOrNull { it.type == "mdhd" } ?: return null
        val minf = children.firstOrNull { it.type == "minf" } ?: return null

        val (mdiaTimescale, mdiaDuration, fixedMdhd) = inspectAndFixMdhd(mdhd.data)
        val (newMinf, cttsShiftTicks) = normalizeMinf(minf.data)
        if (fixedMdhd == null && newMinf == null) return null

        val out = ByteArrayOutputStream(mdiaBox.size + 16)
        for (child in children) {
            when (child.type) {
                "mdhd" -> out.write(fixedMdhd ?: child.data)
                "minf" -> out.write(newMinf ?: child.data)
                else -> out.write(child.data)
            }
        }
        return MdiaNormalizationResult(
            newMdiaBox = wrapBox("mdia", out.toByteArray()),
            cttsShiftTicks = cttsShiftTicks,
            mdiaTimescale = mdiaTimescale,
            mdiaDuration = mdiaDuration
        )
    }

    private fun normalizeMinf(minfBox: ByteArray): Pair<ByteArray?, Long> {
        val hdrLen = boxHeaderSize(minfBox, 0)
        val children = parseChildBoxes(minfBox, hdrLen, minfBox.size)
        val stbl = children.firstOrNull { it.type == "stbl" } ?: return Pair(null, 0L)
        val (newStbl, shiftTicks) = normalizeStbl(stbl.data)
        if (newStbl == null) return Pair(null, 0L)

        val out = ByteArrayOutputStream(minfBox.size)
        for (child in children) {
            if (child.type == "stbl") out.write(newStbl) else out.write(child.data)
        }
        return Pair(wrapBox("minf", out.toByteArray()), shiftTicks)
    }

    private fun normalizeStbl(stblBox: ByteArray): Pair<ByteArray?, Long> {
        val hdrLen = boxHeaderSize(stblBox, 0)
        val children = parseChildBoxes(stblBox, hdrLen, stblBox.size)
        val ctts = children.firstOrNull { it.type == "ctts" } ?: return Pair(null, 0L)

        val converted = convertCttsV1ToV0(ctts.data) ?: return Pair(null, 0L)
        val (newCtts, shiftTicks) = converted
        val out = ByteArrayOutputStream(stblBox.size)
        for (child in children) {
            if (child.type == "ctts") out.write(newCtts) else out.write(child.data)
        }
        return Pair(wrapBox("stbl", out.toByteArray()), shiftTicks)
    }

    /**
     * Converts a `ctts` version 1 box (which may contain negative signed int32 offsets) into a
     * standard `ctts` version 0 box (all unsigned offsets >= 0) by adding `shift = -minOffset`
     * to every entry. Returns `(newCttsBox, shiftTicks)` or `null` if already version 0.
     */
    private fun convertCttsV1ToV0(cttsBox: ByteArray): Pair<ByteArray, Long>? {
        val hdrLen = boxHeaderSize(cttsBox, 0)
        if (cttsBox.size < hdrLen + 8) return null
        val version = cttsBox[hdrLen].toInt() and 0xFF
        if (version == 0) return null

        val bb = ByteBuffer.wrap(cttsBox, hdrLen + 4, cttsBox.size - hdrLen - 4)
        val entryCount = bb.int
        if (entryCount <= 0 || cttsBox.size < hdrLen + 8 + entryCount * 8) return null

        val counts = IntArray(entryCount)
        val offsets = LongArray(entryCount)
        var minOffset = Long.MAX_VALUE
        for (i in 0 until entryCount) {
            counts[i] = bb.int
            val off = bb.int.toLong() // signed int32 in ctts v1
            offsets[i] = off
            if (off < minOffset) minOffset = off
        }

        val shift = if (minOffset < 0L) -minOffset else 0L
        // Guard against 32-bit unsigned overflow
        for (i in 0 until entryCount) {
            if (offsets[i] + shift > 0x7FFFFFFFL) return null
        }

        val payload = ByteBuffer.allocate(8 + entryCount * 8)
        payload.putInt(0) // version = 0, flags = 0
        payload.putInt(entryCount)
        for (i in 0 until entryCount) {
            payload.putInt(counts[i])
            payload.putInt((offsets[i] + shift).toInt())
        }
        return Pair(wrapBox("ctts", payload.array()), shift)
    }

    private fun buildNewEdts(
        mediaTimeTicks: Long,
        mdiaTimescale: Long,
        mdiaDuration: Long,
        mvhdTimescale: Long
    ): ByteArray {
        val segDurMvhd = if (mdiaTimescale > 0L) {
            Math.round(mdiaDuration.toDouble() * mvhdTimescale.toDouble() / mdiaTimescale.toDouble()).coerceAtLeast(1L)
        } else {
            mdiaDuration.coerceAtLeast(1L)
        }
        val useV1 = segDurMvhd > 0x7FFFFFFFL || mediaTimeTicks > 0x7FFFFFFFL
        val elstPayload = if (useV1) {
            ByteBuffer.allocate(8 + 20).apply {
                putInt(0x01000000) // version 1
                putInt(1) // entry_count = 1
                putLong(segDurMvhd)
                putLong(mediaTimeTicks)
                putShort(1) // media_rate_integer = 1
                putShort(0) // media_rate_fraction = 0
            }.array()
        } else {
            ByteBuffer.allocate(8 + 12).apply {
                putInt(0) // version 0
                putInt(1) // entry_count = 1
                putInt(segDurMvhd.toInt())
                putInt(mediaTimeTicks.toInt())
                putShort(1) // media_rate_integer = 1
                putShort(0) // media_rate_fraction = 0
            }.array()
        }
        return wrapBox("edts", wrapBox("elst", elstPayload))
    }

    private fun buildUpdatedEdts(
        existingEdtsBox: ByteArray,
        addMediaTimeTicks: Long,
        mdiaTimescale: Long,
        mdiaDuration: Long,
        mvhdTimescale: Long
    ): ByteArray {
        val hdrLen = boxHeaderSize(existingEdtsBox, 0)
        val elst = parseChildBoxes(existingEdtsBox, hdrLen, existingEdtsBox.size)
            .firstOrNull { it.type == "elst" }
            ?: return buildNewEdts(addMediaTimeTicks, mdiaTimescale, mdiaDuration, mvhdTimescale)

        val eHdr = boxHeaderSize(elst.data, 0)
        if (elst.data.size < eHdr + 8) {
            return buildNewEdts(addMediaTimeTicks, mdiaTimescale, mdiaDuration, mvhdTimescale)
        }
        val ver = elst.data[eHdr].toInt() and 0xFF
        val bb = ByteBuffer.wrap(elst.data, eHdr + 4, elst.data.size - eHdr - 4)
        val count = bb.int
        if (count <= 0) return buildNewEdts(addMediaTimeTicks, mdiaTimescale, mdiaDuration, mvhdTimescale)

        val entries = ArrayList<Triple<Long, Long, Int>>(count)
        var maxVal = 0L
        for (i in 0 until count) {
            val segDur = if (ver == 1) bb.long else (bb.int.toLong() and 0xFFFFFFFFL)
            var mediaTime = if (ver == 1) bb.long else bb.int.toLong()
            val rate = bb.int
            if (mediaTime >= 0L) {
                mediaTime += addMediaTimeTicks
            }
            if (segDur > maxVal) maxVal = segDur
            if (mediaTime > maxVal) maxVal = mediaTime
            entries.add(Triple(segDur, mediaTime, rate))
        }

        val outV1 = maxVal > 0x7FFFFFFFL
        val outBuf = ByteBuffer.allocate(8 + count * (if (outV1) 20 else 12))
        outBuf.putInt(if (outV1) 0x01000000 else 0)
        outBuf.putInt(count)
        for ((segDur, mediaTime, rate) in entries) {
            if (outV1) {
                outBuf.putLong(segDur)
                outBuf.putLong(mediaTime)
            } else {
                outBuf.putInt(segDur.toInt())
                outBuf.putInt(mediaTime.toInt())
            }
            outBuf.putInt(rate)
        }
        return wrapBox("edts", wrapBox("elst", outBuf.array()))
    }

    private fun inspectAndFixMdhd(mdhdBox: ByteArray): Triple<Long, Long, ByteArray?> {
        val hdrLen = boxHeaderSize(mdhdBox, 0)
        if (mdhdBox.size < hdrLen + 24) return Triple(0L, 0L, null)
        val ver = mdhdBox[hdrLen].toInt() and 0xFF
        val bb = ByteBuffer.wrap(mdhdBox)
        val timescale: Long
        val duration: Long
        val langPos: Int
        if (ver == 0) {
            timescale = bb.getInt(hdrLen + 12).toLong() and 0xFFFFFFFFL
            duration = bb.getInt(hdrLen + 16).toLong() and 0xFFFFFFFFL
            langPos = hdrLen + 20
        } else {
            timescale = bb.getInt(hdrLen + 20).toLong() and 0xFFFFFFFFL
            duration = bb.getLong(hdrLen + 24)
            langPos = hdrLen + 32
        }
        if (langPos + 2 <= mdhdBox.size) {
            val lang = bb.getShort(langPos).toInt() and 0xFFFF
            if (lang == 0) {
                val fixed = mdhdBox.copyOf()
                fixed[langPos] = ((ISO_LANG_UND ushr 8) and 0xFF).toByte()
                fixed[langPos + 1] = (ISO_LANG_UND and 0xFF).toByte()
                return Triple(timescale, duration, fixed)
            }
        }
        return Triple(timescale, duration, null)
    }

    private fun readMvhdTimescale(mvhdBox: ByteArray): Long {
        val hdrLen = boxHeaderSize(mvhdBox, 0)
        if (mvhdBox.size < hdrLen + 20) return 0L
        val ver = mvhdBox[hdrLen].toInt() and 0xFF
        val bb = ByteBuffer.wrap(mvhdBox)
        return if (ver == 0) {
            bb.getInt(hdrLen + 12).toLong() and 0xFFFFFFFFL
        } else {
            bb.getInt(hdrLen + 20).toLong() and 0xFFFFFFFFL
        }
    }

    private data class ChildBox(val type: String, val data: ByteArray)

    private fun parseChildBoxes(buf: ByteArray, start: Int, end: Int): List<ChildBox> {
        val list = ArrayList<ChildBox>()
        var pos = start
        val bb = ByteBuffer.wrap(buf)
        while (pos + 8 <= end) {
            var size = bb.getInt(pos).toLong() and 0xFFFFFFFFL
            val type = String(buf, pos + 4, 4, Charsets.US_ASCII)
            if (size == 1L && pos + 16 <= end) {
                size = bb.getLong(pos + 8)
            } else if (size == 0L) {
                size = (end - pos).toLong()
            }
            if (size < 8L || pos + size > end) break
            list.add(ChildBox(type, buf.copyOfRange(pos, (pos + size).toInt())))
            pos += size.toInt()
        }
        return list
    }

    private fun boxHeaderSize(buf: ByteArray, offset: Int): Int {
        val size = ByteBuffer.wrap(buf, offset, 4).int.toLong() and 0xFFFFFFFFL
        return if (size == 1L) 16 else 8
    }

    private fun wrapBox(type: String, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        val out = ByteArray(total)
        val bb = ByteBuffer.wrap(out)
        bb.putInt(total)
        out[4] = type[0].code.toByte()
        out[5] = type[1].code.toByte()
        out[6] = type[2].code.toByte()
        out[7] = type[3].code.toByte()
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun findTopLevelBox(raf: RandomAccessFile, fileLen: Long, target: String): Pair<Long, Long>? {
        var pos = 0L
        val typeBytes = ByteArray(4)
        while (pos + 8L <= fileLen) {
            raf.seek(pos)
            var size = raf.readInt().toLong() and 0xFFFFFFFFL
            raf.readFully(typeBytes)
            val type = String(typeBytes, Charsets.US_ASCII)
            if (size == 1L) {
                size = raf.readLong()
            } else if (size == 0L) {
                size = fileLen - pos
            }
            if (size < 8L || pos + size > fileLen) break
            if (type == target) return pos to (pos + size)
            pos += size
        }
        return null
    }
}
