# Dudu TV

An Android TV (and phone) app that puts **live TV, movies, series and Telegram videos** in one place, with a Hebrew-first interface.

Dudu TV is a player only. It ships with **no accounts, channels or content**: every user adds their own Xtream Codes or M3U sources, and their own Telegram API keys.

## Features

**Live TV**
- A channel guide: logo, cleaned-up channel name (country prefix and quality tags such as RAW / HEVC shown as chips), what's on now with a progress bar (Xtream short EPG).
- A live preview of the focused channel, with sound. It is released before the full-screen player starts, so single-connection accounts keep working.
- Categories, search across channels and categories, favourites (long press), recently watched, channel up/down zapping in the player.
- Choose which provider folders to download at all; a built-in list of free Israeli channels (iptv-org).

**Movies and series**
- Categories, search, details with cast, resume, continue watching, favourites, next episode.
- Opens titles with a short "gold scan" reveal animation.
- Automatic subtitles: Hebrew first, then English — from the file itself, Wizdom or OpenSubtitles. A subtitle panel for language, font (10 bundled Hebrew fonts), size, background and sync.
- "Skip intro" and "next episode" at the credits.

**Telegram**
- QR login; browse a chosen folder (or all chats) and play videos by streaming them.

**Everything else**
- Setup from the phone: Settings shows a QR code that opens a setup page served by the TV on the local network (random one-time token, only while Settings is open).
- An optional encrypted backup profile to move all settings to another TV with a code and a PIN.
- Self-updating; display size; a phone layout with rotation and a floating player window.

## Privacy

- Accounts, passwords and Telegram keys are stored only on the device.
- **Backup profile (optional):** the settings are encrypted on the device with AES-GCM, using a key derived from the user's PIN (PBKDF2, 150,000 rounds). The server stores only the encrypted blob under a random code.
- **Network calls**, besides the user's own sources:
  - update checks to `www.azar.vip`;
  - metadata and subtitle lookups (TVmaze, Wikidata / Wikimedia Commons, Cinemeta, OpenSubtitles via Stremio, Wizdom, TheIntroDB, TMDB images);
  - DNS over HTTPS (Cloudflare, Google), used only when the system DNS fails.
- No analytics and no ads.

## Building

Every push to `main` builds a release APK with GitHub Actions (`.github/workflows/build.yml`). The `publish` job runs on a self-hosted runner and puts the APK on the update server; the app checks `/api/app/dudutv/latest` on every start and installs newer builds itself.

The signing key is not in the repository. CI reads it from the `DUDU_KEYSTORE_B64` secret. To build locally, point `DUDU_KEYSTORE` (with `DUDU_KEYSTORE_PASS`, `DUDU_KEY_ALIAS`, `DUDU_KEY_PASS`) at your own keystore:

```
gradle :app:assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

## Credits

- Players and libraries: AndroidX Media3 (ExoPlayer), Jetpack Compose for TV, OkHttp, Coil, TDLib (via tdl-coroutines).
- Fonts: see [FONTS.md](FONTS.md).

## Disclaimer

Dudu TV does not provide, host or link to any channels or media. Users are responsible for the sources they add and for having the right to watch them.
