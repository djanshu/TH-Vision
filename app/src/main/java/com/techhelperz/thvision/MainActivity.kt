package com.techhelperz.thvision

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.UUID

/**
 * TH Vision home: Live TV / Movies / Series / Favorites / Recent,
 * categories, search, playlist management and settings.
 * Player-only app — see About for the disclaimer.
 */
class MainActivity : AppCompatActivity() {

    private enum class Tab { LIVE, MOVIES, SERIES, FAVORITES, RECENT }

    private lateinit var listView: RecyclerView
    private lateinit var categoryView: RecyclerView
    private lateinit var statusView: TextView
    private lateinit var emptyView: TextView
    private lateinit var loadingView: ProgressBar
    private lateinit var playlistNameView: TextView
    private lateinit var viewButton: Button
    private lateinit var categoryAdapter: CategoryAdapter
    private lateinit var entryAdapter: EntryAdapter

    private var entries: List<Entry> = emptyList()
    private var displayed: List<Entry> = emptyList()
    private var tab: Tab = Tab.LIVE
    private var selectedCategory: String = ALL
    private var query: String = ""
    private var loadGeneration = 0

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.openOutputStream(uri)?.use {
                it.write(Store.exportBackup().toByteArray(Charsets.UTF_8))
            } ?: throw IllegalStateException("Could not open file")
        }.onSuccess {
            toast("Backup saved")
        }.onFailure {
            toast("Backup failed: ${it.message}")
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        Thread {
            val result = runCatching {
                val text = contentResolver.openInputStream(uri)?.use {
                    it.readBytes().toString(Charsets.UTF_8)
                } ?: throw IllegalStateException("Could not read file")
                Store.importBackup(text)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                result.onSuccess { count ->
                    if (count > 0) {
                        toast("Imported $count playlist(s)")
                        loadActivePlaylist(forceRefresh = true)
                    } else {
                        toast("No playlists found in that backup")
                    }
                }.onFailure {
                    toast("Import failed: ${it.message}")
                }
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        setContentView(R.layout.activity_main)

        listView = findViewById(R.id.list)
        categoryView = findViewById(R.id.categories)
        statusView = findViewById(R.id.status)
        emptyView = findViewById(R.id.empty)
        loadingView = findViewById(R.id.loading)
        playlistNameView = findViewById(R.id.playlistName)
        viewButton = findViewById(R.id.viewButton)

        tab = when (Store.defaultSection) {
            Section.LIVE -> Tab.LIVE
            Section.MOVIES -> Tab.MOVIES
            Section.SERIES -> Tab.SERIES
        }

        categoryView.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        categoryAdapter = CategoryAdapter { category ->
            selectedCategory = category
            applyFilter()
        }
        categoryView.adapter = categoryAdapter

        setupEntryList()

        findViewById<Button>(R.id.tabLive).setOnClickListener { selectTab(Tab.LIVE) }
        findViewById<Button>(R.id.tabMovies).setOnClickListener { selectTab(Tab.MOVIES) }
        findViewById<Button>(R.id.tabSeries).setOnClickListener { selectTab(Tab.SERIES) }
        findViewById<Button>(R.id.tabFavorites)
            .setOnClickListener { selectTab(Tab.FAVORITES) }
        findViewById<Button>(R.id.tabRecent).setOnClickListener { selectTab(Tab.RECENT) }
        findViewById<Button>(R.id.playlistsButton)
            .setOnClickListener { showPlaylistsDialog() }
        findViewById<Button>(R.id.refreshButton).setOnClickListener {
            loadActivePlaylist(forceRefresh = true)
        }
        findViewById<Button>(R.id.settingsButton)
            .setOnClickListener { showSettingsDialog() }
        viewButton.setOnClickListener {
            Store.gridView = !Store.gridView
            setupEntryList()
            applyFilter()
        }

        findViewById<EditText>(R.id.search).addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim()?.lowercase() ?: ""
                applyFilter()
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })

        updateTabSelection()
        loadActivePlaylist(forceRefresh = false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Recompute grid columns for the new orientation/screen size.
        setupEntryList()
        applyFilter()
    }

    override fun onResume() {
        super.onResume()
        // Favorites/recents may have changed in the player.
        if (tab == Tab.FAVORITES || tab == Tab.RECENT) applyFilter()
    }

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun setupEntryList() {
        val grid = Store.gridView
        viewButton.text = if (grid) "Grid" else "List"
        listView.layoutManager = if (grid) {
            val widthDp = resources.configuration.screenWidthDp
            GridLayoutManager(this, (widthDp / 180).coerceIn(2, 6))
        } else {
            LinearLayoutManager(this)
        }
        entryAdapter = EntryAdapter(
            grid = grid,
            isFavorite = { Store.isFavorite(it) },
            onClick = { entry, position -> onEntryClicked(entry, position) },
            onLongClick = { entry ->
                val nowFavorite = Store.toggleFavorite(entry)
                toast(
                    if (nowFavorite) "★ Added to Favorites"
                    else "Removed from Favorites"
                )
                applyFilter()
            }
        )
        listView.adapter = entryAdapter
    }

    private fun selectTab(newTab: Tab) {
        tab = newTab
        selectedCategory = ALL
        updateTabSelection()
        applyFilter()
    }

    private fun updateTabSelection() {
        findViewById<Button>(R.id.tabLive).isSelected = tab == Tab.LIVE
        findViewById<Button>(R.id.tabMovies).isSelected = tab == Tab.MOVIES
        findViewById<Button>(R.id.tabSeries).isSelected = tab == Tab.SERIES
        findViewById<Button>(R.id.tabFavorites).isSelected = tab == Tab.FAVORITES
        findViewById<Button>(R.id.tabRecent).isSelected = tab == Tab.RECENT
    }

    private fun tabEntries(): List<Entry> = when (tab) {
        Tab.LIVE -> entries.filter { it.section == Section.LIVE }
        Tab.MOVIES -> entries.filter { it.section == Section.MOVIES }
        Tab.SERIES -> entries.filter { it.section == Section.SERIES }
        Tab.FAVORITES -> Store.favorites()
        Tab.RECENT -> Store.recents()
    }

    private fun applyFilter() {
        val source = tabEntries()
        val categories = listOf(ALL) + source.map { it.category }.distinct().sorted()
        if (selectedCategory !in categories) selectedCategory = ALL
        categoryAdapter.submit(categories, selectedCategory)
        categoryView.visibility =
            if (tab == Tab.FAVORITES || tab == Tab.RECENT) View.GONE else View.VISIBLE

        displayed = source.filter { entry ->
            (selectedCategory == ALL || entry.category == selectedCategory) &&
                (query.isEmpty() || entry.name.lowercase().contains(query) ||
                    entry.category.lowercase().contains(query))
        }
        entryAdapter.submit(displayed)

        emptyView.visibility = if (displayed.isEmpty()) View.VISIBLE else View.GONE
        emptyView.text = when {
            query.isNotEmpty() -> "No results for \"$query\"."
            tab == Tab.FAVORITES ->
                "No favorites yet.\nLong-press a channel to add it here."
            tab == Tab.RECENT -> "Nothing watched yet."
            tab == Tab.MOVIES ->
                "No movies in this playlist.\nAdd your own M3U / Xtream playlist from Playlists."
            tab == Tab.SERIES ->
                "No series in this playlist.\nAdd your own M3U / Xtream playlist from Playlists."
            else -> "No channels loaded.\nCheck your internet and tap Refresh."
        }
        val playlist = Store.activePlaylist()
        playlistNameView.text = playlist?.name ?: getString(R.string.tagline)
        if (loadingView.visibility != View.VISIBLE) {
            statusView.text = "${displayed.size} item(s) • long-press = favorite"
        }
    }

    // ---- Loading -----------------------------------------------------------

    private fun loadActivePlaylist(forceRefresh: Boolean) {
        val playlist = Store.activePlaylist()
        if (playlist == null) {
            entries = emptyList()
            applyFilter()
            return
        }
        playlistNameView.text = playlist.name
        val generation = ++loadGeneration

        // Show cached channels immediately (fast / offline tolerant).
        val cached = Store.loadCache(playlist.id)
        if (cached != null && cached.first.isNotEmpty()) {
            entries = cached.first
            applyFilter()
            if (!forceRefresh) {
                statusView.text = "Loaded from cache • refreshing…"
            }
            fetchEpg(cached.second.ifBlank { playlist.epgUrl }, generation)
        } else {
            entries = emptyList()
            applyFilter()
        }

        loadingView.visibility = View.VISIBLE
        statusView.text = "Loading ${playlist.name}…"
        Thread {
            val result = runCatching { Parsers.loadPlaylist(playlist) }
            runOnUiThread {
                if (isDestroyed || generation != loadGeneration) return@runOnUiThread
                loadingView.visibility = View.GONE
                result.onSuccess { loaded ->
                    entries = loaded.entries
                    // Persist EPG URL discovered from the playlist header.
                    if (loaded.epgUrl.isNotBlank() && loaded.epgUrl != playlist.epgUrl) {
                        val all = Store.playlists().map {
                            if (it.id == playlist.id) it.copy(epgUrl = loaded.epgUrl) else it
                        }
                        Store.savePlaylists(all)
                    }
                    Store.saveCache(playlist.id, loaded.entries, loaded.epgUrl)
                    applyFilter()
                    statusView.text = "${loaded.entries.size} item(s) loaded"
                    fetchEpg(loaded.epgUrl, generation)
                }.onFailure { error ->
                    if (entries.isEmpty()) {
                        applyFilter()
                        statusView.text =
                            "Could not load playlist. Check internet / playlist details."
                        toast("Load failed: ${error.message ?: "unknown error"}")
                    } else {
                        statusView.text = "Offline — showing cached channels"
                    }
                }
            }
        }.start()
    }

    private fun fetchEpg(epgUrl: String, generation: Int) {
        if (epgUrl.isBlank()) return
        Thread {
            val epg = Parsers.fetchEpg(epgUrl)
            runOnUiThread {
                if (isDestroyed || generation != loadGeneration) return@runOnUiThread
                if (epg.isNotEmpty()) {
                    EpgStore.byChannel = epg
                    applyFilter()
                }
            }
        }.start()
    }

    // ---- Playback ------------------------------------------------------------

    private fun onEntryClicked(entry: Entry, position: Int) {
        if (entry.url.isBlank() && entry.seriesId != null) {
            openSeries(entry)
            return
        }
        if (entry.url.isBlank()) {
            toast("This item has no playable link")
            return
        }
        // Queue = currently displayed playable items (live zapping / next-prev).
        val queue = displayed.filter { it.url.isNotBlank() }
        val index = queue.indexOfFirst { it.key() == entry.key() }
            .takeIf { it >= 0 } ?: position.coerceIn(0, (queue.size - 1).coerceAtLeast(0))
        play(queue.ifEmpty { listOf(entry) }, index)
    }

    private fun play(queue: List<Entry>, index: Int) {
        if (queue.isEmpty()) return
        PlayerQueue.entries = queue
        PlayerQueue.index = index.coerceIn(0, queue.lastIndex)
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    private fun openSeries(show: Entry) {
        val playlist = Store.playlists().firstOrNull { it.id == show.playlistId }
            ?: Store.activePlaylist()
        if (playlist == null || !playlist.isXtream) {
            toast("Episodes need the Xtream playlist this series came from")
            return
        }
        loadingView.visibility = View.VISIBLE
        statusView.text = "Loading episodes…"
        Thread {
            val result = runCatching { Parsers.fetchEpisodes(playlist, show) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                loadingView.visibility = View.GONE
                applyFilter()
                result.onSuccess { episodes ->
                    if (episodes.isEmpty()) {
                        toast("No episodes found for ${show.name}")
                    } else {
                        val labels = episodes.map { it.name }.toTypedArray()
                        AlertDialog.Builder(this)
                            .setTitle(show.name)
                            .setItems(labels) { _, which -> play(episodes, which) }
                            .setNegativeButton("Close", null)
                            .show()
                    }
                }.onFailure {
                    toast("Could not load episodes: ${it.message}")
                }
            }
        }.start()
    }

    // ---- Playlists -----------------------------------------------------------

    private fun showPlaylistsDialog() {
        val playlists = Store.playlists()
        val activeId = Store.activePlaylist()?.id
        val labels = playlists.map {
            (if (it.id == activeId) "● " else "○ ") + it.name +
                if (it.isXtream) " (Xtream)" else " (M3U)"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Playlists")
            .setItems(labels) { _, which -> showPlaylistActions(playlists[which]) }
            .setPositiveButton("Add M3U") { _, _ -> showAddM3uDialog(null) }
            .setNeutralButton("Add Xtream") { _, _ -> showAddXtreamDialog(null) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showPlaylistActions(playlist: Playlist) {
        val options = arrayOf("Use this playlist", "Refresh", "Edit", "Remove")
        AlertDialog.Builder(this)
            .setTitle(playlist.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        Store.setActivePlaylistId(playlist.id)
                        entries = emptyList()
                        loadActivePlaylist(forceRefresh = false)
                    }
                    1 -> {
                        Store.setActivePlaylistId(playlist.id)
                        loadActivePlaylist(forceRefresh = true)
                    }
                    2 -> if (playlist.isXtream) {
                        showAddXtreamDialog(playlist)
                    } else {
                        showAddM3uDialog(playlist)
                    }
                    3 -> confirmRemovePlaylist(playlist)
                }
            }
            .show()
    }

    private fun confirmRemovePlaylist(playlist: Playlist) {
        AlertDialog.Builder(this)
            .setTitle("Remove playlist?")
            .setMessage("\"${playlist.name}\" will be removed from this device.")
            .setPositiveButton("Remove") { _, _ ->
                val remaining = Store.playlists().filter { it.id != playlist.id }
                Store.savePlaylists(remaining)
                if (Store.activePlaylist()?.id == playlist.id || remaining.isNotEmpty()) {
                    remaining.firstOrNull()?.let { Store.setActivePlaylistId(it.id) }
                }
                entries = emptyList()
                if (remaining.isEmpty()) {
                    Store.init(this) // restores TH Free Channels
                }
                loadActivePlaylist(forceRefresh = false)
                toast("Playlist removed")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun inputField(hint: String, value: String = "", password: Boolean = false): EditText =
        EditText(this).apply {
            this.hint = hint
            setText(value)
            setSingleLine(true)
            inputType = when {
                password -> InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
        }

    private fun formLayout(vararg fields: EditText): ScrollView {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 24, 56, 8)
            fields.forEach { addView(it) }
        }
        return ScrollView(this).apply { addView(layout) }
    }

    private fun showAddM3uDialog(existing: Playlist?) {
        val nameField = inputField("Playlist name", existing?.name ?: "")
        val urlField = inputField("M3U URL (https://…/playlist.m3u)", existing?.url ?: "")
        val epgField = inputField("EPG XMLTV URL (optional)", existing?.epgUrl ?: "")
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add M3U playlist" else "Edit M3U playlist")
            .setView(formLayout(nameField, urlField, epgField))
            .setPositiveButton("Save") { _, _ ->
                val url = urlField.text.toString().trim()
                if (url.isBlank()) {
                    toast("Enter the M3U URL")
                    return@setPositiveButton
                }
                val playlist = Playlist(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = nameField.text.toString().trim().ifBlank { "My Playlist" },
                    type = "m3u",
                    url = url,
                    epgUrl = epgField.text.toString().trim()
                )
                saveAndLoadPlaylist(playlist, isNew = existing == null)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAddXtreamDialog(existing: Playlist?) {
        val nameField = inputField("Playlist name", existing?.name ?: "")
        val serverField = inputField("Server URL (http://host:port)", existing?.url ?: "")
        val userField = inputField("Username", existing?.username ?: "")
        val passField = inputField("Password", existing?.password ?: "", password = true)
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add Xtream Codes" else "Edit Xtream Codes")
            .setView(formLayout(nameField, serverField, userField, passField))
            .setPositiveButton("Save") { _, _ ->
                val server = serverField.text.toString().trim()
                val user = userField.text.toString().trim()
                val pass = passField.text.toString()
                if (server.isBlank() || user.isBlank() || pass.isBlank()) {
                    toast("Enter server, username and password")
                    return@setPositiveButton
                }
                val playlist = Playlist(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = nameField.text.toString().trim().ifBlank { "Xtream" },
                    type = "xtream",
                    url = Parsers.xtreamBase(server),
                    username = user,
                    password = pass,
                    epgUrl = existing?.epgUrl ?: ""
                )
                saveAndLoadPlaylist(playlist, isNew = existing == null)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Verifies a new/edited playlist loads before saving it. */
    private fun saveAndLoadPlaylist(playlist: Playlist, isNew: Boolean) {
        loadingView.visibility = View.VISIBLE
        statusView.text = "Checking ${playlist.name}…"
        Thread {
            val result = runCatching { Parsers.loadPlaylist(playlist) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                loadingView.visibility = View.GONE
                result.onSuccess { loaded ->
                    if (loaded.entries.isEmpty()) {
                        toast("No channels found in that playlist")
                        applyFilter()
                        return@onSuccess
                    }
                    val toSave = playlist.copy(
                        epgUrl = loaded.epgUrl.ifBlank { playlist.epgUrl }
                    )
                    val all = Store.playlists().toMutableList()
                    val index = all.indexOfFirst { it.id == toSave.id }
                    if (index >= 0) all[index] = toSave else all.add(toSave)
                    Store.savePlaylists(all)
                    Store.setActivePlaylistId(toSave.id)
                    Store.saveCache(toSave.id, loaded.entries, loaded.epgUrl)
                    entries = loaded.entries
                    loadGeneration++
                    applyFilter()
                    statusView.text = "${loaded.entries.size} item(s) loaded"
                    fetchEpg(loaded.epgUrl, loadGeneration)
                    toast(if (isNew) "Playlist added" else "Playlist updated")
                }.onFailure {
                    applyFilter()
                    toast("Could not load playlist: ${it.message ?: "check details"}")
                }
            }
        }.start()
    }

    // ---- Settings / About ------------------------------------------------------

    private fun showSettingsDialog() {
        val options = arrayOf(
            "Default section: ${Store.defaultSection.label}",
            "View: ${if (Store.gridView) "Grid" else "List"}",
            "Background play: ${if (Store.backgroundPlay) "On" else "Off"}",
            "Export backup (playlists + favorites)",
            "Import backup",
            "Clear cache (${Store.cacheSizeKb()} KB)",
            "About TH Vision"
        )
        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showDefaultSectionDialog()
                    1 -> {
                        Store.gridView = !Store.gridView
                        setupEntryList()
                        applyFilter()
                    }
                    2 -> Store.backgroundPlay = !Store.backgroundPlay
                    3 -> exportLauncher.launch("th-vision-backup.json")
                    4 -> importLauncher.launch(arrayOf("application/json", "*/*"))
                    5 -> {
                        Store.clearCache()
                        toast("Cache cleared")
                    }
                    6 -> showAboutDialog()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showDefaultSectionDialog() {
        val sections = Section.values()
        AlertDialog.Builder(this)
            .setTitle("Default section")
            .setSingleChoiceItems(
                sections.map { it.label }.toTypedArray(),
                sections.indexOf(Store.defaultSection)
            ) { dialog, which ->
                Store.defaultSection = sections[which]
                dialog.dismiss()
            }
            .show()
    }

    private fun showAboutDialog() {
        AlertDialog.Builder(this)
            .setTitle("TH Vision")
            .setMessage(
                getString(R.string.version) + "\n" + getString(R.string.tagline) +
                    "\n\n" + getString(R.string.about_text)
            )
            .setPositiveButton("Telegram Channel") { _, _ ->
                runCatching {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/techmalayalamz"))
                    )
                }.onFailure { toast("Could not open Telegram link") }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    companion object {
        private const val ALL = "All"
    }
}
