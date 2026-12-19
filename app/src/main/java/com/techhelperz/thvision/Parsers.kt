package com.techhelperz.thvision

import android.util.Xml
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser

/**
 * Playlist loading: M3U/M3U8 and Xtream Codes, plus XMLTV EPG.
 * All functions here do network I/O — call them off the main thread.
 */
object Parsers {

    data class LoadResult(val entries: List<Entry>, val epgUrl: String)

    private const val MAX_ENTRIES = 30_000

    fun loadPlaylist(playlist: Playlist): LoadResult =
        if (playlist.isXtream) loadXtream(playlist) else loadM3u(playlist)

    // ---- M3U ---------------------------------------------------------------

    private fun loadM3u(playlist: Playlist): LoadResult {
        val text = Net.getText(playlist.url)
        return parseM3u(text, playlist)
    }

    fun parseM3u(text: String, playlist: Playlist): LoadResult {
        val entries = mutableListOf<Entry>()
        var epgUrl = playlist.epgUrl
        var name: String? = null
        var group: String? = null
        var logo: String? = null
        var tvgId: String? = null

        fun attr(line: String, key: String): String? =
            Regex("""$key="([^"]*)"""").find(line)?.groupValues?.getOrNull(1)
                ?.trim()?.ifBlank { null }

        for (rawLine in text.lineSequence()) {
            if (entries.size >= MAX_ENTRIES) break
            val line = rawLine.trim()
            when {
                line.startsWith("#EXTM3U") -> {
                    val found = attr(line, "x-tvg-url") ?: attr(line, "url-tvg")
                        ?: attr(line, "tvg-url")
                    if (!found.isNullOrBlank()) {
                        // Some playlists list several EPG URLs separated by commas.
                        epgUrl = found.split(",").first().trim()
                    }
                }
                line.startsWith("#EXTINF") -> {
                    group = attr(line, "group-title")
                    logo = attr(line, "tvg-logo")
                    tvgId = attr(line, "tvg-id")
                    name = displayName(line)
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val entryName = name?.ifBlank { null } ?: "Channel ${entries.size + 1}"
                    val category = group ?: "General"
                    entries.add(
                        Entry(
                            name = entryName,
                            url = line,
                            logo = logo,
                            category = category,
                            section = classify(entryName, category, line),
                            tvgId = tvgId,
                            playlistId = playlist.id
                        )
                    )
                    name = null; group = null; logo = null; tvgId = null
                }
            }
        }
        return LoadResult(entries, epgUrl)
    }

    /** Name after the attribute list: `#EXTINF:-1 tvg-id="x" group-title="News",Name` */
    private fun displayName(line: String): String? {
        var inQuotes = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') inQuotes = !inQuotes
            if (c == ',' && !inQuotes) {
                return line.substring(i + 1).trim().ifBlank { null }
            }
        }
        return null
    }

    /** M3U has no section field, so classify by group/name/URL heuristics. */
    private fun classify(name: String, group: String, url: String): Section {
        val hay = "$group $name".lowercase()
        val lowerUrl = url.lowercase().substringBefore('?')
        val episodePattern = Regex("""s\d{1,2}\s*e\d{1,3}""")
        return when {
            episodePattern.containsMatchIn(hay) ||
                listOf("series", "season", "web series", "tv shows", "shows")
                    .any { hay.contains(it) } -> Section.SERIES
            listOf("movie", "movies", "vod", "film", "cinema", "films")
                .any { hay.contains(it) } -> Section.MOVIES
            lowerUrl.endsWith(".mp4") || lowerUrl.endsWith(".mkv") ||
                lowerUrl.endsWith(".avi") || lowerUrl.endsWith(".mov") ||
                lowerUrl.endsWith(".webm") -> Section.MOVIES
            else -> Section.LIVE
        }
    }

    // ---- Xtream Codes --------------------------------------------------------

    /** Normalises a server URL the user pasted (with or without player_api.php). */
    fun xtreamBase(raw: String): String {
        var base = raw.trim().trimEnd('/')
        val apiIndex = base.lowercase().indexOf("/player_api.php")
        if (apiIndex >= 0) base = base.substring(0, apiIndex)
        val getIndex = base.lowercase().indexOf("/get.php")
        if (getIndex >= 0) base = base.substring(0, getIndex)
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            base = "http://$base"
        }
        return base.trimEnd('/')
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun apiUrl(playlist: Playlist, action: String? = null, extra: String = ""): String {
        val base = xtreamBase(playlist.url)
        val sb = StringBuilder("$base/player_api.php?username=${enc(playlist.username)}")
            .append("&password=${enc(playlist.password)}")
        if (action != null) sb.append("&action=").append(action)
        if (extra.isNotEmpty()) sb.append(extra)
        return sb.toString()
    }

    fun xtreamEpgUrl(playlist: Playlist): String =
        "${xtreamBase(playlist.url)}/xmltv.php?username=${enc(playlist.username)}" +
            "&password=${enc(playlist.password)}"

    private fun categoryMap(playlist: Playlist, action: String): Map<String, String> {
        val text = Net.getText(apiUrl(playlist, action))
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return emptyMap()
        val map = mutableMapOf<String, String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            map[o.optString("category_id")] = o.optString("category_name", "General")
        }
        return map
    }

    private fun loadXtream(playlist: Playlist): LoadResult {
        // Auth check first so wrong credentials give a clear error.
        val authText = Net.getText(apiUrl(playlist))
        val auth = runCatching { JSONObject(authText) }.getOrNull()
            ?: throw IOException("Server did not return Xtream data. Check the server URL.")
        val userInfo = auth.optJSONObject("user_info")
        if (userInfo != null && userInfo.optInt("auth", 1) == 0) {
            throw IOException("Xtream login failed. Check username and password.")
        }

        val base = xtreamBase(playlist.url)
        val user = enc(playlist.username)
        val pass = enc(playlist.password)
        val entries = mutableListOf<Entry>()

        // Live
        val liveCats = categoryMap(playlist, "get_live_categories")
        val liveArr = jsonArray(Net.getText(apiUrl(playlist, "get_live_streams")))
        for (i in 0 until liveArr.length()) {
            if (entries.size >= MAX_ENTRIES) break
            val o = liveArr.optJSONObject(i) ?: continue
            val streamId = o.optString("stream_id")
            if (streamId.isBlank()) continue
            entries.add(
                Entry(
                    name = o.optString("name", "Channel"),
                    // .m3u8 (HLS) works on most panels; the player retries
                    // with .ts automatically if HLS fails.
                    url = "$base/live/$user/$pass/$streamId.m3u8",
                    logo = o.optString("stream_icon").ifBlank { null },
                    category = liveCats[o.optString("category_id")] ?: "General",
                    section = Section.LIVE,
                    tvgId = o.optString("epg_channel_id").ifBlank { null },
                    playlistId = playlist.id
                )
            )
        }

        // Movies (VOD)
        val vodCats = categoryMap(playlist, "get_vod_categories")
        val vodArr = jsonArray(Net.getText(apiUrl(playlist, "get_vod_streams")))
        for (i in 0 until vodArr.length()) {
            if (entries.size >= MAX_ENTRIES) break
            val o = vodArr.optJSONObject(i) ?: continue
            val streamId = o.optString("stream_id")
            if (streamId.isBlank()) continue
            val ext = o.optString("container_extension", "mp4").ifBlank { "mp4" }
            entries.add(
                Entry(
                    name = o.optString("name", "Movie"),
                    url = "$base/movie/$user/$pass/$streamId.$ext",
                    logo = o.optString("stream_icon").ifBlank { null },
                    category = vodCats[o.optString("category_id")] ?: "General",
                    section = Section.MOVIES,
                    plot = o.optString("plot").ifBlank { null },
                    playlistId = playlist.id
                )
            )
        }

        // Series (shows; episodes are fetched when a show is opened)
        val seriesCats = categoryMap(playlist, "get_series_categories")
        val seriesArr = jsonArray(Net.getText(apiUrl(playlist, "get_series")))
        for (i in 0 until seriesArr.length()) {
            if (entries.size >= MAX_ENTRIES) break
            val o = seriesArr.optJSONObject(i) ?: continue
            val seriesId = o.optString("series_id")
            if (seriesId.isBlank()) continue
            entries.add(
                Entry(
                    name = o.optString("name", "Series"),
                    url = "",
                    logo = o.optString("cover").ifBlank { null },
                    category = seriesCats[o.optString("category_id")] ?: "General",
                    section = Section.SERIES,
                    seriesId = seriesId,
                    plot = o.optString("plot").ifBlank { null },
                    playlistId = playlist.id
                )
            )
        }

        if (entries.isEmpty()) {
            throw IOException("No channels found on this Xtream account.")
        }
        val epg = playlist.epgUrl.ifBlank { xtreamEpgUrl(playlist) }
        return LoadResult(entries, epg)
    }

    private fun jsonArray(text: String): JSONArray =
        runCatching { JSONArray(text) }.getOrDefault(JSONArray())

    /** Episodes for one Xtream series show, ordered by season/episode. */
    fun fetchEpisodes(playlist: Playlist, show: Entry): List<Entry> {
        val seriesId = show.seriesId ?: return emptyList()
        val text = Net.getText(
            apiUrl(playlist, "get_series_info", "&series_id=${enc(seriesId)}")
        )
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        val episodesObj = root.optJSONObject("episodes") ?: return emptyList()
        val base = xtreamBase(playlist.url)
        val user = enc(playlist.username)
        val pass = enc(playlist.password)
        val result = mutableListOf<Entry>()
        val seasons = episodesObj.keys().asSequence()
            .sortedBy { it.toIntOrNull() ?: 0 }.toList()
        for (season in seasons) {
            val arr = episodesObj.optJSONArray(season) ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val episodeId = o.optString("id")
                if (episodeId.isBlank()) continue
                val ext = o.optString("container_extension", "mp4").ifBlank { "mp4" }
                val epNum = o.optInt("episode_num", i + 1)
                val title = o.optString("title").ifBlank { "Episode $epNum" }
                val info = o.optJSONObject("info")
                result.add(
                    Entry(
                        name = "${show.name} S${season.padStart(2, '0')}" +
                            " E${epNum.toString().padStart(2, '0')} - $title",
                        url = "$base/series/$user/$pass/$episodeId.$ext",
                        logo = info?.optString("movie_image")?.ifBlank { null } ?: show.logo,
                        category = show.category,
                        section = Section.SERIES,
                        plot = info?.optString("plot")?.ifBlank { null },
                        playlistId = playlist.id
                    )
                )
            }
        }
        return result
    }

    // ---- XMLTV EPG -----------------------------------------------------------

    /**
     * Streams an XMLTV feed keeping only programmes around "now"
     * (last 2 hours to next 48 hours), with hard caps so a huge EPG
     * cannot run the app out of memory. Failures return an empty map.
     */
    fun fetchEpg(url: String): Map<String, List<Program>> {
        if (url.isBlank()) return emptyMap()
        return runCatching { parseXmltv(url) }.getOrDefault(emptyMap())
    }

    private fun parseXmltv(url: String): Map<String, List<Program>> {
        val now = System.currentTimeMillis()
        val windowStart = now - 2 * 60 * 60 * 1000L
        val windowEnd = now + 48 * 60 * 60 * 1000L
        val byChannel = mutableMapOf<String, MutableList<Program>>()
        var total = 0

        Net.openStream(url).use { input ->
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(input, null)
            var channel: String? = null
            var start = 0L
            var stop = 0L
            var title: String? = null
            var inTitle = false
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT && total < 150_000) {
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "programme" -> {
                            channel = parser.getAttributeValue(null, "channel")
                            start = parseXmltvDate(parser.getAttributeValue(null, "start"))
                            stop = parseXmltvDate(parser.getAttributeValue(null, "stop"))
                            title = null
                        }
                        "title" -> inTitle = true
                    }
                    XmlPullParser.TEXT -> if (inTitle && title == null) {
                        title = parser.text?.trim()
                    }
                    XmlPullParser.END_TAG -> when (parser.name) {
                        "title" -> inTitle = false
                        "programme" -> {
                            val ch = channel
                            val t = title
                            if (!ch.isNullOrBlank() && !t.isNullOrBlank() &&
                                stop > windowStart && start < windowEnd && stop > start
                            ) {
                                val list = byChannel.getOrPut(ch) { mutableListOf() }
                                if (list.size < 80) {
                                    list.add(Program(t, start, stop))
                                    total++
                                }
                                // Also index lowercase for case-insensitive tvg-ids.
                                val lower = ch.lowercase()
                                if (lower != ch) {
                                    val lowerList =
                                        byChannel.getOrPut(lower) { mutableListOf() }
                                    if (lowerList.size < 80) {
                                        lowerList.add(Program(t, start, stop))
                                    }
                                }
                            }
                            channel = null; title = null
                        }
                    }
                }
                event = parser.next()
            }
        }
        byChannel.values.forEach { it.sortBy { p -> p.startMs } }
        return byChannel
    }

    private fun parseXmltvDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val value = raw.trim()
        val patterns = listOf(
            "yyyyMMddHHmmss Z",
            "yyyyMMddHHmmss",
            "yyyyMMddHHmm Z",
            "yyyyMMddHHmm"
        )
        for (pattern in patterns) {
            try {
                val format = SimpleDateFormat(pattern, Locale.US)
                if (!pattern.contains("Z")) format.timeZone = TimeZone.getDefault()
                return format.parse(value)?.time ?: 0L
            } catch (_: Exception) {
                // try next pattern
            }
        }
        return 0L
    }
}
