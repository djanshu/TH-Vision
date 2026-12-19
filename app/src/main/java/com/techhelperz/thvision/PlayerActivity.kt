package com.techhelperz.thvision

import android.app.PictureInPictureParams
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Rational
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlin.math.abs

/**
 * MX Player-style player for TH Vision, adapted from TH Player's proven
 * player (including its v1.4.0 pinch-to-zoom):
 * - two-finger pinch zoom 1x-4x, drag to pan while zoomed, double-tap resets
 * - swipe to seek (VOD) / swipe to zap channels (Live), volume + brightness
 * - double-tap ±10s (VOD) or prev/next channel (Live)
 * - rotation button (portrait <-> landscape, works with auto-rotate off)
 * - aspect modes, speed, audio/subtitle tracks, lock, PiP, background play,
 *   sleep timer, buffering indicator, live auto-reconnect with retry
 * All controls are real focusable buttons, so D-pad/TV remotes can reach them.
 */
class PlayerActivity : AppCompatActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var titleText: TextView
    private lateinit var epgText: TextView
    private lateinit var indicator: TextView
    private lateinit var topOverlay: View
    private lateinit var bottomOverlay: View
    private lateinit var unlockButton: Button
    private lateinit var buffering: ProgressBar
    private lateinit var errorBox: View
    private lateinit var errorText: TextView
    private lateinit var aspectButton: Button
    private lateinit var speedButton: Button
    private lateinit var favButton: Button
    private lateinit var playPauseButton: Button

    private var queue: List<Entry> = emptyList()
    private var index: Int = 0
    private var locked = false
    private var uiVisible = true
    private var aspectIndex = 0
    private var retryCount = 0
    private var triedTsFallback = false
    private var currentUrl: String = ""

    // Pinch-to-zoom state, applied to the PlayerView content frame so the
    // controller UI itself does not scale (same approach as TH Player).
    private var contentFrame: AspectRatioFrameLayout? = null
    private var zoomScale = 1f
    private var zoomTransX = 0f
    private var zoomTransY = 0f

    private val handler = Handler(Looper.getMainLooper())
    private var sleepRunnable: Runnable? = null
    private var retryRunnable: Runnable? = null
    private val saveRunnable = object : Runnable {
        override fun run() {
            saveResume()
            handler.postDelayed(this, 5_000)
        }
    }

    private val subtitleLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) addExternalSubtitle(uri) }

    private val entry: Entry? get() = queue.getOrNull(index)
    private val isLive: Boolean get() = entry?.section == Section.LIVE
    private val isTv: Boolean
        get() = packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        setContentView(R.layout.activity_player)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        queue = PlayerQueue.entries.filter { it.url.isNotBlank() }
        index = PlayerQueue.index.coerceIn(0, (queue.size - 1).coerceAtLeast(0))
        if (queue.isEmpty()) {
            Toast.makeText(this, "Nothing to play", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        playerView = findViewById(R.id.playerView)
        contentFrame = playerView.findViewById(androidx.media3.ui.R.id.exo_content_frame)
        titleText = findViewById(R.id.title)
        epgText = findViewById(R.id.epgLine)
        indicator = findViewById(R.id.indicator)
        topOverlay = findViewById(R.id.topOverlay)
        bottomOverlay = findViewById(R.id.bottomOverlay)
        unlockButton = findViewById(R.id.unlockButton)
        buffering = findViewById(R.id.buffering)
        errorBox = findViewById(R.id.errorBox)
        errorText = findViewById(R.id.errorText)
        aspectButton = findViewById(R.id.aspectButton)
        speedButton = findViewById(R.id.speedButton)
        favButton = findViewById(R.id.favButton)
        playPauseButton = findViewById(R.id.playPauseButton)

        // Rotation makes no sense on a TV; hide it there (never crash).
        if (isTv) findViewById<Button>(R.id.rotateButton).visibility = View.GONE

        player = ExoPlayer.Builder(this).build()
        playerView.player = player
        player.repeatMode = Player.REPEAT_MODE_OFF
        player.addListener(playerListener)

        setupButtons()
        setupGestures()
        enterImmersive()
        playCurrent(resume = true)
        handler.postDelayed(saveRunnable, 5_000)
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            buffering.visibility =
                if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            if (playbackState == Player.STATE_READY) {
                retryCount = 0
                errorBox.visibility = View.GONE
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            playPauseButton.text = if (isPlaying) "❚❚ Pause" else "▶ Play"
        }

        override fun onPlayerError(error: PlaybackException) {
            buffering.visibility = View.GONE
            // Xtream live HLS sometimes fails where plain .ts works: try once.
            if (isLive && !triedTsFallback && currentUrl.endsWith(".m3u8")) {
                triedTsFallback = true
                currentUrl = currentUrl.removeSuffix(".m3u8") + ".ts"
                showIndicator("Reconnecting…")
                startPlayback(currentUrl, resume = false)
                return
            }
            // Live streams drop: auto-reconnect a few times with backoff.
            if (isLive && retryCount < 5) {
                retryCount++
                val delay = retryCount * 2_000L
                showIndicator("Connection lost — retry $retryCount/5…")
                retryRunnable?.let { handler.removeCallbacks(it) }
                val runnable = Runnable {
                    if (!isDestroyed) startPlayback(currentUrl, resume = false)
                }
                retryRunnable = runnable
                handler.postDelayed(runnable, delay)
                return
            }
            errorText.text = "Could not play this " +
                (if (isLive) "channel" else "video") +
                ".\nThe stream may be offline or the link may have expired." +
                "\n(${error.errorCodeName})"
            errorBox.visibility = View.VISIBLE
            findViewById<Button>(R.id.retryButton).requestFocus()
        }
    }

    // ---- Playback ------------------------------------------------------------

    private fun playCurrent(resume: Boolean) {
        val current = entry ?: return
        retryCount = 0
        triedTsFallback = false
        currentUrl = current.url
        resetZoom()
        updateTitle()
        Store.addRecent(current)
        startPlayback(currentUrl, resume)
    }

    private fun startPlayback(url: String, resume: Boolean) {
        val current = entry ?: return
        errorBox.visibility = View.GONE
        buffering.visibility = View.VISIBLE
        player.setWakeMode(if (isLive) C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL)
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.parse(url))
            .setMediaId(current.key())
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(current.name)
                    .build()
            )
            .build()
        player.setMediaItem(mediaItem)
        player.prepare()
        if (resume && !isLive) {
            val saved = Store.resumePosition(current)
            if (saved > 5_000) {
                player.seekTo(saved)
                showIndicator("Resumed at ${formatDuration(saved)}")
            }
        }
        player.playWhenReady = true
    }

    private fun zap(delta: Int) {
        if (queue.isEmpty()) return
        saveResume()
        val target = index + delta
        if (target !in queue.indices) {
            showIndicator(if (delta > 0) "Last item" else "First item")
            return
        }
        index = target
        PlayerQueue.index = index
        playCurrent(resume = true)
        showIndicator(entry?.name ?: "")
    }

    private fun updateTitle() {
        val current = entry ?: return
        titleText.text = current.name
        epgText.text = if (current.section == Section.LIVE) {
            EpgStore.line(current) ?: current.category
        } else {
            current.category
        }
        favButton.text = if (Store.isFavorite(current)) "★ Favorite" else "☆ Favorite"
        findViewById<Button>(R.id.prevButton).isEnabled = index > 0
        findViewById<Button>(R.id.nextButton).isEnabled = index < queue.lastIndex
    }

    private fun saveResume() {
        if (!::player.isInitialized) return
        val current = entry ?: return
        if (current.section == Section.LIVE) return
        Store.saveResumePosition(current, player.currentPosition, player.duration)
    }

    // ---- Buttons ---------------------------------------------------------------

    private fun setupButtons() {
        findViewById<Button>(R.id.backButton).setOnClickListener { finish() }
        findViewById<Button>(R.id.rotateButton).setOnClickListener { rotateScreen() }
        findViewById<Button>(R.id.lockButton).setOnClickListener { setLocked(true) }
        unlockButton.setOnClickListener { setLocked(false) }
        findViewById<Button>(R.id.prevButton).setOnClickListener { zap(-1) }
        findViewById<Button>(R.id.nextButton).setOnClickListener { zap(1) }
        playPauseButton.setOnClickListener {
            if (player.isPlaying) player.pause() else player.play()
        }
        favButton.setOnClickListener {
            val current = entry ?: return@setOnClickListener
            val nowFavorite = Store.toggleFavorite(current)
            updateTitle()
            showIndicator(if (nowFavorite) "★ Added to Favorites" else "Removed from Favorites")
        }
        aspectButton.setOnClickListener { cycleAspect() }
        speedButton.setOnClickListener { showSpeedDialog() }
        findViewById<Button>(R.id.audioButton).setOnClickListener {
            showTrackDialog(C.TRACK_TYPE_AUDIO, "Audio track")
        }
        findViewById<Button>(R.id.subtitleButton).setOnClickListener {
            showSubtitleDialog()
        }
        findViewById<Button>(R.id.pipButton).setOnClickListener { enterPip() }
        findViewById<Button>(R.id.moreButton).setOnClickListener { showMoreDialog() }
        findViewById<Button>(R.id.retryButton).setOnClickListener {
            retryCount = 0
            triedTsFallback = false
            currentUrl = entry?.url ?: currentUrl
            startPlayback(currentUrl, resume = true)
        }
    }

    /**
     * Rotation button: toggles portrait <-> landscape and locks that axis
     * until pressed again. Uses explicit requestedOrientation, so it works
     * even when system auto-rotate is turned off.
     */
    private fun rotateScreen() {
        val isLandscape = resources.configuration.orientation ==
            Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (isLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        showIndicator(if (isLandscape) "Portrait" else "Landscape")
    }

    private fun setLocked(value: Boolean) {
        locked = value
        topOverlay.visibility = if (value) View.GONE else View.VISIBLE
        bottomOverlay.visibility = if (value) View.GONE else View.VISIBLE
        unlockButton.visibility = if (value) View.VISIBLE else View.GONE
        if (value) playerView.hideController() else playerView.showController()
        showIndicator(if (value) "Controls locked" else "Controls unlocked")
    }

    private fun toggleUi() {
        uiVisible = !uiVisible
        topOverlay.visibility = if (uiVisible) View.VISIBLE else View.GONE
        bottomOverlay.visibility = if (uiVisible) View.VISIBLE else View.GONE
        if (uiVisible) playerView.showController() else playerView.hideController()
    }

    // ---- Aspect / speed / tracks ------------------------------------------------

    private fun cycleAspect() {
        val labels = listOf("Fit", "Fill", "Zoom", "Stretch", "16:9", "4:3")
        aspectIndex = (aspectIndex + 1) % labels.size
        resetZoom()
        val frame = contentFrame
        when (labels[aspectIndex]) {
            "Fit" -> {
                restoreVideoAspect()
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            "Fill" -> {
                restoreVideoAspect()
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
            }
            "Zoom" -> {
                restoreVideoAspect()
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            }
            "Stretch" -> {
                // Force the frame to the screen ratio: video stretches to fill.
                if (frame != null && playerView.height > 0) {
                    frame.setAspectRatio(
                        playerView.width.toFloat() / playerView.height.toFloat()
                    )
                }
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            "16:9" -> {
                frame?.setAspectRatio(16f / 9f)
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            "4:3" -> {
                frame?.setAspectRatio(4f / 3f)
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
        }
        aspectButton.text = labels[aspectIndex]
        showIndicator(labels[aspectIndex])
    }

    private fun restoreVideoAspect() {
        val size = player.videoSize
        if (size.width > 0 && size.height > 0) {
            val ratio = size.width * size.pixelWidthHeightRatio / size.height
            contentFrame?.setAspectRatio(ratio)
        }
    }

    private fun showSpeedDialog() {
        val speeds = floatArrayOf(0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 2.5f, 3.0f)
        val labels = speeds.map { "${it}x" }.toTypedArray()
        val current = speeds.indexOfFirst {
            abs(it - player.playbackParameters.speed) < 0.01f
        }
        AlertDialog.Builder(this)
            .setTitle("Playback speed")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                player.setPlaybackSpeed(speeds[which])
                speedButton.text = labels[which]
                dialog.dismiss()
            }
            .show()
    }

    private fun showSubtitleDialog() {
        val options = arrayOf(
            "Subtitle track", "Add external subtitle (.srt / .vtt)", "Turn subtitles off"
        )
        AlertDialog.Builder(this)
            .setTitle("Subtitles")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showTrackDialog(C.TRACK_TYPE_TEXT, "Subtitle track")
                    1 -> subtitleLauncher.launch(arrayOf("*/*"))
                    2 -> {
                        player.trackSelectionParameters =
                            player.trackSelectionParameters.buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                .build()
                        Toast.makeText(this, "Subtitles off", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun showTrackDialog(trackType: Int, title: String) {
        val groups = player.currentTracks.groups.filter { it.type == trackType }
        if (groups.isEmpty()) {
            Toast.makeText(this, "No $title available in this video", Toast.LENGTH_SHORT)
                .show()
            return
        }
        val labels = mutableListOf<String>()
        val choices = mutableListOf<Pair<Int, Int>>()
        groups.forEachIndexed { groupIndex, group ->
            for (trackIndex in 0 until group.length) {
                val format = group.getTrackFormat(trackIndex)
                val name = format.label ?: format.language ?: "Track ${labels.size + 1}"
                val extra = buildString {
                    if (!format.language.isNullOrBlank() && format.label != null) {
                        append(" (${format.language})")
                    }
                    if (format.codecs != null) append(" • ${format.codecs}")
                }
                labels.add(name + extra)
                choices.add(groupIndex to trackIndex)
            }
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, which ->
                val (groupIndex, trackIndex) = choices[which]
                val group = groups[groupIndex]
                player.trackSelectionParameters =
                    player.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(trackType, false)
                        .setOverrideForType(
                            TrackSelectionOverride(group.mediaTrackGroup, trackIndex)
                        )
                        .build()
            }
            .show()
    }

    private fun addExternalSubtitle(uri: Uri) {
        val name = displayName(uri).lowercase()
        val mime = when {
            name.endsWith(".vtt") -> MimeTypes.TEXT_VTT
            name.endsWith(".ass") || name.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            else -> MimeTypes.APPLICATION_SUBRIP
        }
        val position = player.currentPosition
        val wasPlaying = player.isPlaying
        val subtitle = MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(mime)
            .setLanguage("en")
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val currentItem = player.currentMediaItem ?: return
        val updated = currentItem.buildUpon()
            .setSubtitleConfigurations(listOf(subtitle))
            .build()
        player.setMediaItem(updated, position)
        player.prepare()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
        player.playWhenReady = wasPlaying
        Toast.makeText(this, "Subtitle added", Toast.LENGTH_SHORT).show()
    }

    private fun displayName(uri: Uri): String {
        var name = uri.lastPathSegment ?: "subtitle.srt"
        try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (col >= 0 && cursor.moveToFirst()) {
                    cursor.getString(col)?.let { name = it }
                }
            }
        } catch (_: Exception) {
        }
        return name
    }

    // ---- More / PiP / sleep -------------------------------------------------------

    private fun showMoreDialog() {
        val options = arrayOf(
            "Rotate screen",
            "Reset zoom",
            "Sleep timer",
            "Background play: ${if (Store.backgroundPlay) "On" else "Off"}",
            "Repeat: ${if (player.repeatMode == Player.REPEAT_MODE_ONE) "One" else "Off"}"
        )
        AlertDialog.Builder(this)
            .setTitle("More")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> rotateScreen()
                    1 -> {
                        resetZoom()
                        showIndicator("Zoom 100%")
                    }
                    2 -> showSleepTimerDialog()
                    3 -> {
                        Store.backgroundPlay = !Store.backgroundPlay
                        showIndicator(
                            "Background play ${if (Store.backgroundPlay) "on" else "off"}"
                        )
                    }
                    4 -> {
                        player.repeatMode =
                            if (player.repeatMode == Player.REPEAT_MODE_ONE) {
                                Player.REPEAT_MODE_OFF
                            } else {
                                Player.REPEAT_MODE_ONE
                            }
                        showIndicator(
                            if (player.repeatMode == Player.REPEAT_MODE_ONE) {
                                "Repeat one"
                            } else {
                                "Repeat off"
                            }
                        )
                    }
                }
            }
            .show()
    }

    private fun showSleepTimerDialog() {
        val labels = arrayOf("Off", "15 minutes", "30 minutes", "45 minutes", "60 minutes")
        val minutes = intArrayOf(0, 15, 30, 45, 60)
        AlertDialog.Builder(this)
            .setTitle("Sleep timer")
            .setItems(labels) { _, which ->
                sleepRunnable?.let { handler.removeCallbacks(it) }
                if (minutes[which] > 0) {
                    val runnable = Runnable {
                        if (::player.isInitialized) player.pause()
                        Toast.makeText(
                            this, "Sleep timer: playback paused", Toast.LENGTH_LONG
                        ).show()
                    }
                    sleepRunnable = runnable
                    handler.postDelayed(runnable, minutes[which] * 60_000L)
                    showIndicator("Sleep in ${minutes[which]} min")
                } else {
                    showIndicator("Sleep timer off")
                }
            }
            .show()
    }

    private fun enterPip() {
        resetZoom()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isTv) {
            try {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
                enterPictureInPictureMode(params)
            } catch (_: Exception) {
                Toast.makeText(this, "Picture-in-picture not available", Toast.LENGTH_SHORT)
                    .show()
            }
        } else {
            Toast.makeText(this, "Picture-in-picture not available", Toast.LENGTH_SHORT)
                .show()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (::player.isInitialized && player.isPlaying && !Store.backgroundPlay && !isTv) {
            enterPip()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        topOverlay.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        bottomOverlay.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        playerView.useController = !isInPictureInPictureMode
    }

    /** TV remote channel keys zap channels, like a set-top box. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                zap(1)
                true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                zap(-1)
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    // ---- Pinch zoom (from TH Player v1.4.0) ---------------------------------------

    private fun applyZoom() {
        val frame = contentFrame ?: return
        val maxX = (playerView.width * (zoomScale - 1f) / 2f).coerceAtLeast(0f)
        val maxY = (playerView.height * (zoomScale - 1f) / 2f).coerceAtLeast(0f)
        zoomTransX = zoomTransX.coerceIn(-maxX, maxX)
        zoomTransY = zoomTransY.coerceIn(-maxY, maxY)
        frame.pivotX = frame.width / 2f
        frame.pivotY = frame.height / 2f
        frame.scaleX = zoomScale
        frame.scaleY = zoomScale
        frame.translationX = zoomTransX
        frame.translationY = zoomTransY
    }

    private fun resetZoom() {
        zoomScale = 1f
        zoomTransX = 0f
        zoomTransY = 0f
        applyZoom()
    }

    // ---- Gestures (from TH Player, live-aware) --------------------------------------

    private fun setupGestures() {
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        var gestureMode = 0 // 1 = brightness, 2 = volume, 3 = seek / zap
        var startBrightness = 0.5f
        var startVolume = 0
        var seekStartPosition = 0L
        var seekDeltaMs = 0L
        var swipeDx = 0f

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                gestureMode = 0
                seekDeltaMs = 0
                swipeDx = 0f
                val currentBrightness = window.attributes.screenBrightness
                startBrightness = if (currentBrightness < 0) 0.5f else currentBrightness
                startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                seekStartPosition = if (::player.isInitialized) player.currentPosition else 0L
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (locked) return true
                val width = playerView.width.toFloat()
                if (e.x in width * 0.35f..width * 0.65f) {
                    if (player.isPlaying) player.pause() else player.play()
                    showIndicator(if (player.isPlaying) "▶" else "❚❚")
                } else {
                    toggleUi()
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (locked) return true
                // While zoomed in, double-tap resets zoom instead of
                // seeking/zapping; at 1x the usual actions are unchanged.
                if (zoomScale > 1.01f) {
                    resetZoom()
                    showIndicator("Zoom 100%")
                    return true
                }
                val width = playerView.width.toFloat()
                when {
                    e.x < width * 0.4f -> {
                        if (isLive) {
                            zap(-1)
                        } else {
                            player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0))
                            showIndicator("−10s")
                        }
                    }
                    e.x > width * 0.6f -> {
                        if (isLive) {
                            zap(1)
                        } else {
                            val duration = player.duration
                            val target = player.currentPosition + 10_000
                            player.seekTo(
                                if (duration > 0) target.coerceAtMost(duration) else target
                            )
                            showIndicator("+10s")
                        }
                    }
                    else -> if (player.isPlaying) player.pause() else player.play()
                }
                return true
            }

            override fun onScroll(
                e1: MotionEvent?, e2: MotionEvent,
                distanceX: Float, distanceY: Float
            ): Boolean {
                if (locked || e1 == null) return true
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                swipeDx = dx
                if (gestureMode == 0 && (abs(dx) > 24 || abs(dy) > 24)) {
                    gestureMode = when {
                        abs(dx) > abs(dy) -> 3
                        e1.x < playerView.width / 2 -> 1
                        else -> 2
                    }
                }
                when (gestureMode) {
                    1 -> {
                        val change = -dy / playerView.height.coerceAtLeast(1)
                        val brightness = (startBrightness + change).coerceIn(0.01f, 1f)
                        val attrs = window.attributes
                        attrs.screenBrightness = brightness
                        window.attributes = attrs
                        showIndicator("Brightness ${(brightness * 100).toInt()}%")
                    }
                    2 -> {
                        val maxVolume = audioManager.getStreamMaxVolume(
                            AudioManager.STREAM_MUSIC
                        ).coerceAtLeast(1)
                        val change = (-dy / playerView.height.coerceAtLeast(1) * maxVolume)
                        val volume = (startVolume + change).toInt().coerceIn(0, maxVolume)
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
                        showIndicator("Volume ${(volume * 100 / maxVolume)}%")
                    }
                    3 -> {
                        if (isLive) {
                            // Horizontal swipe on Live = channel zapping,
                            // applied on finger-up so it never fights seek.
                            showIndicator(
                                if (dx < 0) "Next channel ▶" else "◀ Prev channel"
                            )
                        } else {
                            seekDeltaMs =
                                (dx / playerView.width.coerceAtLeast(1) * 120_000).toLong()
                            val target = (seekStartPosition + seekDeltaMs).coerceAtLeast(0)
                            val sign = if (seekDeltaMs >= 0) "+" else "−"
                            showIndicator(
                                "$sign${formatDuration(abs(seekDeltaMs))}" +
                                    "  •  ${formatDuration(target)}"
                            )
                        }
                    }
                }
                return true
            }
        })

        val gestureLayer = findViewById<View>(R.id.gestureLayer)

        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean =
                    !locked

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (locked) return false
                    val oldScale = zoomScale
                    val newScale = (oldScale * detector.scaleFactor).coerceIn(1f, 4f)
                    if (newScale == oldScale) return true
                    // Keep the content under the pinch focal point stationary.
                    val focusX = detector.focusX + gestureLayer.left
                    val focusY = detector.focusY + gestureLayer.top
                    val centerX = playerView.width / 2f
                    val centerY = playerView.height / 2f
                    zoomTransX = focusX - centerX -
                        newScale * (focusX - centerX - zoomTransX) / oldScale
                    zoomTransY = focusY - centerY -
                        newScale * (focusY - centerY - zoomTransY) / oldScale
                    zoomScale = newScale
                    applyZoom()
                    showIndicator("Zoom ${(zoomScale * 100).toInt()}%")
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    if (zoomScale < 1.05f) resetZoom() else applyZoom()
                }
            }
        )

        var multiTouchActive = false
        var panActive = false
        var downX = 0f
        var downY = 0f
        var lastPanX = 0f
        var lastPanY = 0f

        gestureLayer.setOnTouchListener { _, event ->
            if (locked) {
                detector.onTouchEvent(event)
                return@setOnTouchListener true
            }
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // Second finger down: pinch takes over; cancel any
                    // single-finger seek/volume/brightness in progress.
                    multiTouchActive = true
                    panActive = false
                    gestureMode = 0
                    seekDeltaMs = 0
                }
                MotionEvent.ACTION_DOWN -> {
                    multiTouchActive = false
                    panActive = false
                    downX = event.x
                    downY = event.y
                    lastPanX = event.x
                    lastPanY = event.y
                    detector.onTouchEvent(event)
                }
                MotionEvent.ACTION_MOVE -> {
                    when {
                        multiTouchActive -> Unit // pinch handled above
                        zoomScale > 1.01f -> {
                            if (!panActive &&
                                (abs(event.x - downX) > 24 || abs(event.y - downY) > 24)
                            ) {
                                panActive = true
                                lastPanX = event.x
                                lastPanY = event.y
                            } else if (panActive) {
                                zoomTransX += event.x - lastPanX
                                zoomTransY += event.y - lastPanY
                                lastPanX = event.x
                                lastPanY = event.y
                                applyZoom()
                            } else {
                                detector.onTouchEvent(event)
                            }
                        }
                        else -> detector.onTouchEvent(event)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (multiTouchActive || panActive) {
                        // End of a pinch/pan: don't let it become a tap.
                        multiTouchActive = false
                        panActive = false
                    } else {
                        detector.onTouchEvent(event)
                        if (event.actionMasked == MotionEvent.ACTION_UP && gestureMode == 3) {
                            if (isLive) {
                                if (abs(swipeDx) > playerView.width * 0.18f) {
                                    zap(if (swipeDx < 0) 1 else -1)
                                }
                            } else if (seekDeltaMs != 0L) {
                                val duration = player.duration
                                var target =
                                    (seekStartPosition + seekDeltaMs).coerceAtLeast(0)
                                if (duration > 0) target = target.coerceAtMost(duration)
                                player.seekTo(target)
                            }
                        }
                    }
                }
                else -> {
                    if (!multiTouchActive) detector.onTouchEvent(event)
                }
            }
            true
        }
    }

    // ---- Helpers / lifecycle ---------------------------------------------------------

    private fun showIndicator(text: String) {
        if (text.isBlank()) return
        indicator.text = text
        indicator.visibility = View.VISIBLE
        handler.removeCallbacksAndMessages(INDICATOR_TOKEN)
        val runnable = Runnable { indicator.visibility = View.GONE }
        handler.postAtTime(
            runnable, INDICATOR_TOKEN,
            android.os.SystemClock.uptimeMillis() + 900
        )
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = (ms / 1000).coerceAtLeast(0)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }

    private fun enterImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotation (button or sensor) must not lose zoom/pan state.
        playerView.post { applyZoom() }
    }

    override fun onPause() {
        super.onPause()
        saveResume()
        if (::player.isInitialized && !Store.backgroundPlay && !isInPictureInPictureMode) {
            player.pause()
        }
    }

    override fun onDestroy() {
        saveResume()
        handler.removeCallbacks(saveRunnable)
        sleepRunnable?.let { handler.removeCallbacks(it) }
        retryRunnable?.let { handler.removeCallbacks(it) }
        if (::player.isInitialized) {
            player.removeListener(playerListener)
            player.release()
        }
        super.onDestroy()
    }

    companion object {
        private val INDICATOR_TOKEN = Any()
    }
}
