package com.example.browserbridge.database

import androidx.room.TypeConverter
import com.example.browserbridge.hls.HlsAudioTrack
import com.example.browserbridge.hls.HlsSubtitleTrack
import com.example.browserbridge.hls.HlsVariant
import org.json.JSONArray
import org.json.JSONObject

/** Type converters for storing complex HLS types as JSON strings in Room. */
class StreamTypeConverters {

    @TypeConverter
    fun fromVariantsJson(json: String): List<HlsVariant> = try {
        val arr = JSONArray(json)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            HlsVariant(
                url = if (o.has("url")) o.optString("url") else "",
                bandwidth = o.getInt("bandwidth"),
                averageBandwidth = if (o.has("averageBandwidth")) o.optInt("averageBandwidth") else null,
                resolution = if (o.has("resolution")) o.optString("resolution") else null,
                videoCodec = if (o.has("videoCodec")) o.optString("videoCodec") else null,
                audioCodec = if (o.has("audioCodec")) o.optString("audioCodec") else null,
                framesPerSecond = if (o.has("framesPerSecond")) o.optDouble("framesPerSecond").toFloat() else null,
                videoRange = if (o.has("videoRange")) o.optString("videoRange") else null,
                audioGroup = if (o.has("audioGroup")) o.optString("audioGroup") else null,
                subtitleGroup = if (o.has("subtitleGroup")) o.optString("subtitleGroup") else null
            )
        }
    } catch (_: Exception) { emptyList() }

    @TypeConverter
    fun toVariantsJson(variants: List<HlsVariant>): String {
        val arr = JSONArray()
        variants.forEach { v ->
            val o = JSONObject()
            o.put("url", v.url ?: "")
            o.put("bandwidth", v.bandwidth)
            v.averageBandwidth?.let { o.put("averageBandwidth", it) }
            v.resolution?.let { o.put("resolution", it) }
            v.videoCodec?.let { o.put("videoCodec", it) }
            v.audioCodec?.let { o.put("audioCodec", it) }
            v.framesPerSecond?.let { o.put("framesPerSecond", it) }
            v.videoRange?.let { o.put("videoRange", it) }
            v.audioGroup?.let { o.put("audioGroup", it) }
            v.subtitleGroup?.let { o.put("subtitleGroup", it) }
            arr.put(o)
        }
        return arr.toString()
    }

    @TypeConverter
    fun fromAudioJson(json: String): List<HlsAudioTrack> = try {
        val arr = JSONArray(json)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            HlsAudioTrack(
                url = if (o.has("url")) o.optString("url") else "",
                name = o.getString("name"),
                language = if (o.has("language")) o.optString("language") else null,
                characteristics = if (o.has("characteristics")) o.optString("characteristics") else null,
                intrinsic = o.getBoolean("intrinsic"),
                groupId = if (o.has("groupId")) o.optString("groupId") else null,
                isDefault = o.getBoolean("isDefault"),
                isAutoselect = o.getBoolean("isAutoselect"),
                isForced = o.getBoolean("isForced"),
                instreamId = if (o.has("instreamId")) o.optString("instreamId") else null
            )
        }
    } catch (_: Exception) { emptyList() }

    @TypeConverter
    fun toAudioJson(tracks: List<HlsAudioTrack>): String {
        val arr = JSONArray()
        tracks.forEach { t ->
            val o = JSONObject()
            o.put("name", t.name)
            t.url?.let { o.put("url", it) }
            t.language?.let { o.put("language", it) }
            t.characteristics?.let { o.put("characteristics", it) }
            o.put("intrinsic", t.intrinsic)
            t.groupId?.let { o.put("groupId", it) }
            o.put("isDefault", t.isDefault)
            o.put("isAutoselect", t.isAutoselect)
            o.put("isForced", t.isForced)
            t.instreamId?.let { o.put("instreamId", it) }
            arr.put(o)
        }
        return arr.toString()
    }

    @TypeConverter
    fun fromSubtitleJson(json: String): List<HlsSubtitleTrack> = try {
        val arr = JSONArray(json)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            HlsSubtitleTrack(
                url = if (o.has("url")) o.optString("url") else "",
                name = o.getString("name"),
                language = if (o.has("language")) o.optString("language") else null,
                characteristics = if (o.has("characteristics")) o.optString("characteristics") else null,
                intrinsic = o.getBoolean("intrinsic"),
                groupId = if (o.has("groupId")) o.optString("groupId") else null,
                isDefault = o.getBoolean("isDefault"),
                isAutoselect = o.getBoolean("isAutoselect"),
                isForced = o.getBoolean("isForced"),
                instreamId = if (o.has("instreamId")) o.optString("instreamId") else null
            )
        }
    } catch (_: Exception) { emptyList() }

    @TypeConverter
    fun toSubtitleJson(tracks: List<HlsSubtitleTrack>): String {
        val arr = JSONArray()
        tracks.forEach { t ->
            val o = JSONObject()
            o.put("name", t.name)
            t.url?.let { o.put("url", it) }
            t.language?.let { o.put("language", it) }
            t.characteristics?.let { o.put("characteristics", it) }
            o.put("intrinsic", t.intrinsic)
            t.groupId?.let { o.put("groupId", it) }
            o.put("isDefault", t.isDefault)
            o.put("isAutoselect", t.isAutoselect)
            o.put("isForced", t.isForced)
            t.instreamId?.let { o.put("instreamId", it) }
            arr.put(o)
        }
        return arr.toString()
    }
}
