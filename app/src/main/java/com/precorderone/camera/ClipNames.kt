package com.precorderone.camera

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * How saved clips are called. Free of Android classes, tested on the PC.
 *
 * A clip saved at 14:32 on 5 December 2026 is "261205_1432_Precorder.mp4", its original
 * "261205_1432_Precorder_Original.mp4". The part without "_Original" and ".mp4" is the stem: that is what people
 * type and see. "_Original" is never typed: an original always ends with it, a finished clip never does.
 */
object ClipNames {
    const val ORIGINAL_SUFFIX = "_Original"
    const val EXTENSION = ".mp4"

    /** The word of a new clip's name that says nothing yet: the one to type over. */
    const val DEFAULT_WORD = "Precorder"

    /** Longer names are cut: folders take 255 bytes at most, and the suffixes need their room. */
    private const val MAX_STEM_LENGTH = 100

    private val FORBIDDEN = Regex("""[\\/:*?"<>|\u0000-\u001F]""")
    private val DATED = Regex("""^(\d{6})_(\d{4})(_.*)?$""")
    private val LEGACY = Regex("""^precorder_(\d{10,})(_.*)?$""")

    /** "261205_1432_Precorder" for a clip saved at [timeMs]. */
    fun stem(timeMs: Long, zone: TimeZone = TimeZone.getDefault()): String =
        SimpleDateFormat("yyMMdd_HHmm", Locale.US).apply { timeZone = zone }.format(Date(timeMs)) + "_" + DEFAULT_WORD

    fun result(stem: String): String = stem + EXTENSION

    fun original(stem: String): String = stem + ORIGINAL_SUFFIX + EXTENSION

    fun isOriginalName(fileName: String): Boolean = withoutExtension(fileName).endsWith(ORIGINAL_SUFFIX, ignoreCase = true)

    /** [fileName] without ".mp4" and without "_Original". */
    fun stemOf(fileName: String): String = withoutSuffix(withoutExtension(fileName))

    private fun withoutExtension(fileName: String): String =
        if (fileName.endsWith(EXTENSION, ignoreCase = true)) fileName.dropLast(EXTENSION.length) else fileName

    private fun withoutSuffix(name: String): String {
        var stem = name
        // Typed twice, it is taken away twice.
        while (stem.endsWith(ORIGINAL_SUFFIX, ignoreCase = true)) stem = stem.dropLast(ORIGINAL_SUFFIX.length)
        return stem
    }

    /**
     * [stem] if neither a clip nor an original of that name is among [taken] (file names; upper and lower case count
     * as the same), otherwise the first of stem_2, stem_3 … that is free: two clips saved within one minute.
     */
    fun free(stem: String, taken: Collection<String>): String {
        val used = taken.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        fun isFree(candidate: String) =
            result(candidate).lowercase(Locale.ROOT) !in used && original(candidate).lowercase(Locale.ROOT) !in used
        if (isFree(stem)) return stem
        var number = 2
        while (!isFree("${stem}_$number")) number++
        return "${stem}_$number"
    }

    /**
     * What was typed as a name, as a stem: without the signs a file name must not have, without ".mp4" and
     * "_Original" at its end, and not longer than a folder takes. Null if nothing is left.
     */
    fun cleaned(typed: String): String? {
        val stem = withoutSuffix(withoutExtension(typed.replace(FORBIDDEN, "").trim()))
            .trim().trim('.').take(MAX_STEM_LENGTH).trim()
        return stem.ifEmpty { null }
    }

    /**
     * What to mark in [stem] when it is shown to be changed, as start and end: the word "Precorder" of a name the
     * app gave, so that typing replaces just that; nothing (the end of the name twice) for any other name.
     */
    fun selection(stem: String): Pair<Int, Int> {
        val at = if (DATED.matches(stem)) stem.indexOf(DEFAULT_WORD) else -1
        return if (at >= 0) at to at + DEFAULT_WORD.length else stem.length to stem.length
    }

    /**
     * When the clip called [fileName] was saved, as far as its name tells: to the minute for a name of today's kind,
     * to the millisecond for one of the first versions ("precorder_1764930000000.mp4"). Null for any other name.
     */
    fun timeOf(fileName: String, zone: TimeZone = TimeZone.getDefault()): Long? {
        val stem = stemOf(fileName)
        LEGACY.matchEntire(stem)?.let { return it.groupValues[1].toLongOrNull() }
        val dated = DATED.matchEntire(stem) ?: return null
        return runCatching {
            SimpleDateFormat("yyMMddHHmm", Locale.US).apply {
                timeZone = zone
                isLenient = false
            }.parse(dated.groupValues[1] + dated.groupValues[2])?.time
        }.getOrNull()
    }
}
