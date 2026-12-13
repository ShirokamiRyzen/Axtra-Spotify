# Axtra Spotify Plugin

Spotify network source plugin for **Axtra MP**, built on [`axtra-network`](https://github.com/fahrez182/axtra-network) (SDK `0.3.0`).

## Features

- **Full `NetworkSource` implementation**:
  - `search` for **Songs**, **Artists**, **Albums**, and **Playlists** via Spotify's Web Player unofficial API (`open.spotify.com/api/token` with dynamic TOTP + `api.spotify.com/v1`), plus direct Spotify link resolution in search.
  - `playlist` (up to 2,000 tracks + special `"LIKED"` playlist for user's Liked Songs), `album`, `artist` (top tracks & albums), `song`, `similar` (recommendations + artist fallback), `feed` (Recently Played + Top Tracks + Liked Songs when logged in; New Releases when anonymous), `lyrics` (Spotify native `color-lyrics` synced LRC when logged in + LRCLIB synced fallback), `video` (matched Official Music Video), `exportSettings`/`importSettings`, and `link` (`open.spotify.com`, `play.spotify.com`, `spotify:...`, `spotify.link`, `spoti.fi`).
- **Cookie (`sp_dc`) & Multi-Mode Authentication**:
  - Works **without login** via anonymous Web Player TOTP tokens (+ Embed `__NEXT_DATA__` fallback).
  - Paste your `sp_dc` cookie (or full `open.spotify.com` Cookie header) in Settings to unlock Liked Songs, personalized Feed, and Spotify's native synced lyrics.
  - Optional Spotify Developer `Client ID` + `Client Secret` fallback for catalog queries.
- **Full-length plain-HTTP audio stream resolution (`stream`)**:
  - Because Spotify's native audio is DRM-encrypted and Axtra MP requires plain HTTP(S) range-readable `NetStream`, Spotify tracks are accurately matched (title, artist, album, duration, ISRC) via **YouTube Music InnerTube** multi-client fallback (`VISIONOS` → `ANDROID_VR` → `IOS` → `TVHTML5_SIMPLY`) with `Range` verification, loudness LUFS, and caching — just like Spotube.
- **Lightweight Settings & Diagnostics screen**:
  - Plain Android Views (no Compose / AppCompat) accessible from Axtra MP's **Network** tab (`frb.axtra.network.action.SETTINGS`).
  - Import Spotify Liked Songs, Mix, or any Spotify playlist/album link directly into Axtra MP's Library.

## Building

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

## Testing via ADB

```bash
adb shell "content call --uri content://io.github.axtraplugins.ryzumi.spotify.source --method search --arg '{\"query\":\"daft punk\",\"kind\":\"SONGS\"}'"
```
