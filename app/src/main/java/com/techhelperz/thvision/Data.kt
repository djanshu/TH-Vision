package com.techhelperz.thvision

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * TH Vision data model + on-device storage.
 *
 * TH Vision is a player only: it ships with one built-in playlist of free,
 * official public streams ("TH Free Channels") and otherwise plays only
 * playlists the user adds themselves (M3U link or Xtream Codes account).
 */

enum class Section(val label: String) {
    LIVE("Live TV"),
    MOVIES("Movies"),
    SERIES("Series")
}

/** A user playlist: either an M3U URL or an Xtream Codes account. */
data class Playlist(
    val id: String,
    var name: String,
    val type: String, // "m3u" or "xtream"
    var url: String, // M3U URL, or Xtream server base URL
    var username: String = "",
    var password: String = "",
    var epgUrl: String = ""
) {
    val isXtream: Boolean get() = type == "xtream"

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("type", type).put("url", url)
        .put("username", username).put("password", password).put("epgUrl", epgUrl)

    companion object {
        fun fromJson(o: JSONObject): Playlist = Playlist(
            id = o.optString("id"),
            name = o.optString("name", "Playlist"),
            type = o.optString("type", "m3u"),
            url = o.optString("url"),
            username = o.optString("username"),
            password = o.optString("password"),
            epgUrl = o.optString("epgUrl")
        )
    }
}

/** One playable item (live channel, movie, series show or episode). */
data class Entry(
    val name: String,
    val url: String, // empty for an Xtream series show (episodes fetched on tap)
    val logo: String? = null,
    val category: String = "General",
    val section: Section = Section.LIVE,
    val tvgId: String? = null,
    val seriesId: String? = null,
    val plot: String? = null,
    val playlistId: String = ""
) {
    /** Stable identity for favorites / recents / resume. */
    fun key(): String =
        "$playlistId|${section.name}|${seriesId ?: url}|$name"

    fun toJson(): JSONObject = JSONObject()
        .put("name", name).put("url", url).put("logo", logo ?: "")
        .put("category", category).put("section", section.name)
        .put("tvgId", tvgId ?: "").put("seriesId", seriesId ?: "")
        .put("plot", plot ?: "").put("playlistId", playlistId)

    companion object {
        fun fromJson(o: JSONObject): Entry = Entry(
            name = o.optString("name"),
            url = o.optString("url"),
            logo = o.optString("logo").ifBlank { null },
            category = o.optString("category", "General"),
            section = runCatching { Section.valueOf(o.optString("section", "LIVE")) }
                .getOrDefault(Section.LIVE),
            tvgId = o.optString("tvgId").ifBlank { null },
            seriesId = o.optString("seriesId").ifBlank { null },
            plot = o.optString("plot").ifBlank { null },
            playlistId = o.optString("playlistId")
        )
    }
}

data class Program(val title: String, val startMs: Long, val endMs: Long)

/** In-memory EPG for the currently loaded playlist (now/next lookups). */
object EpgStore {
    @Volatile
    var byChannel: Map<String, List<Program>> = emptyMap()

    fun nowNext(tvgId: String?): Pair<Program?, Program?> {
        if (tvgId.isNullOrBlank()) return null to null
        val list = byChannel[tvgId] ?: byChannel[tvgId.lowercase()] ?: return null to null
        val now = System.currentTimeMillis()
        val current = list.firstOrNull { now in it.startMs until it.endMs }
        val next = list.firstOrNull { it.startMs > now }
        return current to next
    }

    /** Short "Now: … • Next: …" line, or null when no EPG matches. */
    fun line(entry: Entry): String? {
        val (now, next) = nowNext(entry.tvgId)
        if (now == null && next == null) return null
        return buildString {
            if (now != null) append("Now: ${now.title}")
            if (next != null) {
                if (isNotEmpty()) append("  •  ")
                append("Next: ${next.title}")
            }
        }
    }
}

/** Queue handed to the player without blowing the intent size limit. */
object PlayerQueue {
    var entries: List<Entry> = emptyList()
    var index: Int = 0
}

object Store {
    const val DEFAULT_PLAYLIST_ID = "th-free"
    const val DEFAULT_PLAYLIST_URL =
        "https://raw.githubusercontent.com/djanshu/helperzplaylist/main/playlist"

    private lateinit var prefs: SharedPreferences
    private lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences("thvision", Context.MODE_PRIVATE)
        if (playlists().isEmpty()) {
            savePlaylists(
                listOf(
                    Playlist(
                        id = DEFAULT_PLAYLIST_ID,
                        name = "TH Free Channels",
                        type = "m3u",
                        url = DEFAULT_PLAYLIST_URL
                    )
                )
            )
            setActivePlaylistId(DEFAULT_PLAYLIST_ID)
        }
    }

    // ---- Playlists -------------------------------------------------------

    fun playlists(): List<Playlist> {
        val raw = prefs.getString("playlists", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { Playlist.fromJson(arr.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }

    fun savePlaylists(list: List<Playlist>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("playlists", arr.toString()).apply()
    }

    fun activePlaylist(): Playlist? {
        val list = playlists()
        val id = prefs.getString("active_playlist", null)
        return list.firstOrNull { it.id == id } ?: list.firstOrNull()
    }

    fun setActivePlaylistId(id: String) {
        prefs.edit().putString("active_playlist", id).apply()
    }

    // ---- Parsed-channel cache (fast, offline-tolerant reopen) ------------

    private fun cacheFile(playlistId: String): File =
        File(appContext.cacheDir, "entries_${playlistId.hashCode()}.json")

    fun saveCache(playlistId: String, entries: List<Entry>, epgUrl: String) {
        runCatching {
            val arr = JSONArray()
            entries.forEach { arr.put(it.toJson()) }
            val root = JSONObject().put("epgUrl", epgUrl).put("entries", arr)
            cacheFile(playlistId).writeText(root.toString())
        }
    }

    /** Returns cached entries + EPG URL, or null when nothing is cached. */
    fun loadCache(playlistId: String): Pair<List<Entry>, String>? {
        val file = cacheFile(playlistId)
        if (!file.exists()) return null
        return runCatching {
            val root = JSONObject(file.readText())
            val arr = root.getJSONArray("entries")
            val entries = List(arr.length()) { Entry.fromJson(arr.getJSONObject(it)) }
            entries to root.optString("epgUrl")
        }.getOrNull()
    }

    fun clearCache() {
        runCatching {
            appContext.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    fun cacheSizeKb(): Long = runCatching {
        (appContext.cacheDir.listFiles()?.sumOf { it.length() } ?: 0L) / 1024
    }.getOrDefault(0L)

    // ---- Favorites / recents / resume ------------------------------------

    private fun entryListPref(key: String): MutableList<Entry> {
        val raw = prefs.getString(key, null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            MutableList(arr.length()) { Entry.fromJson(arr.getJSONObject(it)) }
        }.getOrDefault(mutableListOf())
    }

    private fun saveEntryListPref(key: String, list: List<Entry>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(key, arr.toString()).apply()
    }

    fun favorites(): List<Entry> = entryListPref("favorites")

    fun isFavorite(entry: Entry): Boolean = favorites().any { it.key() == entry.key() }

    /** Toggles favorite; returns true when it is now a favorite. */
    fun toggleFavorite(entry: Entry): Boolean {
        val list = entryListPref("favorites")
        val existing = list.indexOfFirst { it.key() == entry.key() }
        return if (existing >= 0) {
            list.removeAt(existing)
            saveEntryListPref("favorites", list)
            false
        } else {
            list.add(0, entry)
            saveEntryListPref("favorites", list)
            true
        }
    }

    fun recents(): List<Entry> = entryListPref("recents")

    fun addRecent(entry: Entry) {
        val list = entryListPref("recents")
        list.removeAll { it.key() == entry.key() }
        list.add(0, entry)
        saveEntryListPref("recents", list.take(50))
    }

    fun resumePosition(entry: Entry): Long =
        prefs.getLong("resume_${entry.key().hashCode()}", 0L)

    fun saveResumePosition(entry: Entry, positionMs: Long, durationMs: Long) {
        val key = "resume_${entry.key().hashCode()}"
        val editor = prefs.edit()
        if (entry.section == Section.LIVE || positionMs <= 0 ||
            (durationMs > 0 && positionMs > durationMs - 10_000)
        ) {
            editor.remove(key)
        } else {
            editor.putLong(key, positionMs)
        }
        editor.apply()
    }

    // ---- Settings ----------------------------------------------------------

    var gridView: Boolean
        get() = prefs.getBoolean("grid_view", true)
        set(value) = prefs.edit().putBoolean("grid_view", value).apply()

    var defaultSection: Section
        get() = runCatching {
            Section.valueOf(prefs.getString("default_section", "LIVE") ?: "LIVE")
        }.getOrDefault(Section.LIVE)
        set(value) = prefs.edit().putString("default_section", value.name).apply()

    var backgroundPlay: Boolean
        get() = prefs.getBoolean("background_play", false)
        set(value) = prefs.edit().putBoolean("background_play", value).apply()

    // ---- Backup / restore --------------------------------------------------

    fun exportBackup(): String = JSONObject()
        .put("app", "TH Vision")
        .put("version", 1)
        .put("playlists", JSONArray().also { arr -> playlists().forEach { arr.put(it.toJson()) } })
        .put("favorites", JSONArray().also { arr -> favorites().forEach { arr.put(it.toJson()) } })
        .put("recents", JSONArray().also { arr -> recents().forEach { arr.put(it.toJson()) } })
        .toString(2)

    /** Imports a backup; returns the number of playlists imported. */
    fun importBackup(json: String): Int {
        val root = JSONObject(json)
        val arr = root.optJSONArray("playlists") ?: JSONArray()
        val imported = List(arr.length()) { Playlist.fromJson(arr.getJSONObject(it)) }
            .filter { it.id.isNotBlank() && it.url.isNotBlank() }
        if (imported.isEmpty()) return 0
        savePlaylists(imported)
        setActivePlaylistId(imported.first().id)
        root.optJSONArray("favorites")?.let { favs ->
            saveEntryListPref(
                "favorites",
                List(favs.length()) { Entry.fromJson(favs.getJSONObject(it)) }
            )
        }
        root.optJSONArray("recents")?.let { recs ->
            saveEntryListPref(
                "recents",
                List(recs.length()) { Entry.fromJson(recs.getJSONObject(it)) }
            )
        }
        return imported.size
    }
}
