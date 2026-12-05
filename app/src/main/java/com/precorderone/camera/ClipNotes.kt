package com.precorderone.camera

import org.json.JSONArray
import org.json.JSONObject

/**
 * What an original carries about itself, behind its mark ([OriginalTag]): the rate it was recorded at, when that was
 * ([recordedAtMs], 0 if unknown) and how its finished clip is to be made from it: where it runs in slow motion or as
 * a time lapse ([regions]), where it is cut ([trimStartUs], [trimEndUs]; 0 as the end means the clip runs to its
 * last picture) and how many pictures per second the finished clip shows at most ([playbackFps]; null: as many as
 * were recorded, 60 at most, as before this could be chosen). All times are recording time since the first picture.
 * The original itself is never changed by an edit: it keeps every picture.
 *
 * [result] names the finished clip last made from this original, and [rendered] is the [edit] that clip shows. When
 * the two differ, the edit was saved without making the clip anew.
 */
data class ClipNotes(
    val recordFps: Int,
    val regions: List<SlowRegion> = emptyList(),
    val trimStartUs: Long = 0L,
    val trimEndUs: Long = 0L,
    val result: String? = null,
    val rendered: String? = null,
    val playbackFps: Int? = null,
    val recordedAtMs: Long = 0L
) {
    /**
     * Regions, cuts and frame rate in one line: two notes with the same edit give the same finished clip. Without a
     * frame rate the line is the one older versions wrote, so their clips still count as up to date.
     */
    val edit: String
        get() = "$trimStartUs-$trimEndUs|" + regions.joinToString(";") { "${it.startUs}-${it.endUs}x${it.factor}" } +
            (playbackFps?.let { "@$it" } ?: "")

    /** Pictures per second the finished clip shows at most. */
    val resultFps: Int get() = playbackFps ?: recordFps.coerceIn(1, MAX_DEFAULT_FPS)

    /** Whether the finished clip, if it still exists, shows this edit. */
    val resultIsCurrent: Boolean get() = result != null && rendered == edit

    fun plan(durationUs: Long): SpeedPlan = SpeedPlan(regions, durationUs, trimStartUs, trimEndUs)

    /**
     * The same notes as an original of [durationUs] takes them: regions in order and inside the clip, the cuts
     * inside it too, and an end cut at the last picture written as none. Notes that went through here compare equal
     * when they mean the same.
     */
    fun tidied(durationUs: Long): ClipNotes {
        val plan = plan(durationUs)
        return copy(
            regions = plan.regions,
            trimStartUs = plan.startUs,
            trimEndUs = if (plan.untilUs == Long.MAX_VALUE) 0L else plan.endUs
        )
    }

    fun toJson(): String = JSONObject()
        .put("app", "Precorder-One")
        .put("kind", "Original")
        .put("version", 1)
        .put("recordFps", recordFps)
        .put("trimStartUs", trimStartUs)
        .put("trimEndUs", trimEndUs)
        .put("regions", JSONArray().apply {
            regions.forEach { put(JSONObject().put("startUs", it.startUs).put("endUs", it.endUs).put("factor", it.factor)) }
        })
        .apply {
            if (result != null) put("result", result)
            if (rendered != null) put("rendered", rendered)
            if (playbackFps != null) put("playbackFps", playbackFps)
            if (recordedAtMs > 0L) put("recordedAtMs", recordedAtMs)
        }
        .toString()

    companion object {
        /** More pictures per second make many players stumble; a clip only has more when that was asked for. */
        const val MAX_DEFAULT_FPS = 60

        /** Notes from the text behind an original's mark, or null if it is not such a text. */
        fun fromJson(text: String): ClipNotes? = runCatching {
            val json = JSONObject(text)
            val regions = json.optJSONArray("regions") ?: JSONArray()
            ClipNotes(
                recordFps = json.getInt("recordFps"),
                regions = (0 until regions.length()).map { index ->
                    val region = regions.getJSONObject(index)
                    SlowRegion(region.getLong("startUs"), region.getLong("endUs"), region.getDouble("factor"))
                },
                trimStartUs = json.optLong("trimStartUs", 0L),
                trimEndUs = json.optLong("trimEndUs", 0L),
                result = json.optString("result", "").ifEmpty { null },
                rendered = json.optString("rendered", "").ifEmpty { null },
                playbackFps = json.optInt("playbackFps", 0).takeIf { it > 0 },
                recordedAtMs = json.optLong("recordedAtMs", 0L)
            )
        }.getOrNull()
    }
}
