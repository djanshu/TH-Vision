# TH Vision

**TH Vision** is a free, open-source Android IPTV player by **Techhelperz** —
an OTT Navigator-style player built from scratch with AndroidX Media3
(ExoPlayer). It is an original app and is not affiliated with OTT Navigator.

📣 **Telegram channel:** https://t.me/techmalayalamz
▶️ **YouTube / Instagram:** @tech_helperz

> **Player only.** TH Vision does not provide, host or sell any TV channels,
> movies or subscriptions, and no paid content is included. The built-in
> "TH Free Channels" list contains only free, official public streams.
> You add your own playlists and must have the right to watch that content.

## Features

- 📺 **Live TV / Movies / Series** sections with categories and search
- ➕ **Playlists** — add multiple playlists by M3U/M3U8 link or Xtream Codes
  (server + username + password); switch, edit, remove and refresh them
- ✅ **TH Free Channels** preloaded (free official streams, updated online)
- 🗓️ **EPG programme guide** — now/next programme on live channels
  (XMLTV from the playlist header or Xtream `xmltv.php`)
- ★ **Favorites** (long-press any item) and **Recently watched**
- ▦ **Grid / list view**, channel logos and posters
- 💾 **Backup / restore** playlists + favorites as a JSON file
  (the backup contains your Xtream password — keep the file private)
- 📱🖥️ **Phone, tablet, Android TV and Fire TV** — one codebase,
  D-pad/remote friendly with clear focus highlights, TV banner included

### Video player (MX Player-style)

- 🔍 **Pinch-to-zoom** video 1x–4x, drag to pan while zoomed,
  double-tap to reset zoom
- ⟳ **Rotation button** — portrait ↔ landscape, works even when system
  auto-rotate is off
- 👆 **Gestures** — swipe to seek (movies/series) or zap channels (live),
  swipe right side for volume, left side for brightness,
  double-tap ±10s (or prev/next channel on live)
- 📐 **Aspect ratio**: Fit / Fill / Zoom / Stretch / 16:9 / 4:3
- ⏩ **Playback speed** 0.25x–3.0x, 🎧 audio tracks, 💬 subtitle tracks
  (+ external `.srt` / `.vtt` / `.ass` subtitles)
- 🔒 Controls lock, 🖼️ picture-in-picture, background play, sleep timer
- ↩️ **Resume playback** for movies and episodes
- 🔁 Live auto-reconnect with retry if a stream drops

## Build

Requirements: JDK 17 and Gradle 8.9 (or Android Studio).

```bash
gradle assembleDebug
```

The APK is created at `app/build/outputs/apk/debug/app-debug.apk`.
Every push to `main` also builds the APK automatically with GitHub Actions,
and pushing a tag like `v1.0.0` publishes a GitHub Release with the APK attached.

## Tech

- Kotlin, AndroidX, Material 3
- AndroidX Media3 ExoPlayer (HLS + DASH)
- Minimum Android: 8.0 (API 26)

## License

MIT — see [LICENSE](LICENSE). AndroidX Media3 is licensed under Apache License 2.0.
