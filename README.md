# Jellyfin Client Lite for Android

The phone version of [jellyfin-client-lite](https://github.com/Epiklal/jellyfin-client-lite):
a small music player for Jellyfin. You open it, it shuffles your whole music
library, and that's pretty much it. You can also download music and keep
listening when the server is out of reach.

It's a native Android app (Kotlin, Jetpack Compose, Media3/ExoPlayer). Streams
go out untouched, with no transcoding, so the server has very little to do.

> The interface comes in English and German. It follows your system language.
> On Android 13 and later you can pick a language just for this app under
> Settings → Apps → Jellyfin Client Lite → Language.

<p>
  <img src="docs/demo.gif" width="24%" alt="Scrolling the library, starting a track and swiping to the next one">
  <img src="docs/now-playing.png" width="24%" alt="Now playing with the album cover">
  <img src="docs/lyrics.png" width="24%" alt="Synced lyrics with the current line highlighted">
  <img src="docs/devices.png" width="24%" alt="List of devices that can be controlled">
</p>

*Recorded with a test server; the artists and covers are made up.*

## What it does

- shuffles your entire library and reshuffles when it reaches the end. A
  sorted order (artist, album, track) is available as well. The shuffle spreads
  artists out, so you don't get five songs from the same one in a row.
- plays in the background, with controls in the notification, on the lock
  screen, and from headset or Bluetooth buttons. Unplugging headphones pauses
  playback.
- swipe on the cover, title or lyrics in "now playing": left for the next
  track, right for the previous one, down to close the screen. The bar at the
  bottom of the track list reacts to left and right as well, and swiping it up
  opens "now playing". A swipe to the right always goes to the previous track,
  while the button first jumps back to the start if the song has played for
  more than three seconds.
- remembers your library, so after the first run it starts right away and only
  reloads when something changed on the server
- synced lyrics that follow along with the song; tap a line to jump there.
  Plain lyrics are shown too.
- search across title, artist and album; every word has to match
- "show album" for any track, even when several albums share one folder
- downloads: single tracks, whole albums, every result of a search, or the
  whole library (menu above the track list, or in the settings). From 100
  tracks on, the app first shows the total size and the free space on the
  phone. Cover and lyrics are saved alongside. By default this only happens on
  Wi-Fi. Downloads keep running with the app closed and pick up where they
  stopped after a lost connection or a restart.
- offline mode: if the server can't be reached, the app plays your downloads
  instead. That also works mid-song with the app closed, and the full library
  comes back on its own once the network returns.
- tells your server what's playing, like the official apps do: it shows up
  under active devices in the dashboard, and play counts and "recently played"
  stay up to date. You can turn this off.
- can be controlled from other devices: while the app runs, other Jellyfin apps
  (the desktop version, this app on another phone, Jellyfin Web) list the phone
  as a device and can play music on it, pause, skip, seek and change its
  volume. You can turn this off in the settings. When nothing plays and the app
  is in the background, Android may freeze it, and the phone drops out of those
  lists until you open the app again.
- controls other devices: the cast button above the track list and in "now
  playing" lists them. Pick one, and the play buttons, the swipe gestures, the
  volume keys and a tap on a track work on that device, while the phone keeps
  playing whatever it played. The arrows next to a device move your queue and
  position there and pause the phone. Devices signed in as another Jellyfin
  user only show up if the server allows your account to control other users.
- light and dark theme, following the system or set by hand, with an optional
  pure black background for OLED screens. On Android 12 and later it can take
  its colors from your wallpaper (Material You) or keep the app's red.
- logs in with Quick Connect (confirm a code in another Jellyfin app) or with
  username and password. The password is never stored, only the access token.

## Install

Download `jellyfin-client-lite-<version>.apk` from the
[releases page](https://github.com/Epiklal/jellyfin-client-lite-mobile/releases),
open it on the phone and allow installing apps from your browser or file
manager when Android asks. Updates install over the old version and keep your
login and downloads.

The APK is signed with this certificate (SHA-256), so you can check it with
`apksigner verify --print-certs`:

```
4C:C2:DC:79:C0:6A:0D:8B:3C:24:F2:EB:6A:82:CA:E1:9C:0C:49:E1:37:28:25:C7:8B:B7:4A:08:24:7A:CC:D5
```

Requires Android 8.0 (API 26) or later.

## First start

1. Enter your server address, e.g. `192.168.1.10:8096`. `http://` is added if
   you leave it out.
2. Log in with Quick Connect or your username and password.
3. The library loads (a few seconds for a few thousand tracks), and playback
   starts if "Start playing right away" is on.

Plain `http://` is allowed because most home servers don't use TLS. The app
warns you if you use it for an address that looks like it's on the internet,
since the password would travel unencrypted. A LAN address, `.local`, or a
Tailscale address is fine.

## Building

You need JDK 17 or later and the Android SDK (platform 35). Android Studio
brings both, or point `local.properties` at an SDK you already have:

```
sdk.dir=/home/you/Android/Sdk
```

Then:

```bash
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest    # unit tests (shuffle, albums, search, download queue, ...)
```

A release build (`./gradlew assembleRelease`) is signed when a
`keystore.properties` file sits in the project folder (it is ignored by git):

```properties
storeFile=/path/to/release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Without it the release APK comes out unsigned. A build signed with a different
key cannot be installed over the official one; uninstall that first.

## How it's put together

| Part | What it does |
| --- | --- |
| `data/JellyfinApi.kt` | Jellyfin REST calls (login, Quick Connect, library, lyrics, playback reports). The token goes in a header, never in URLs. |
| `data/Library.kt` | Library cache with change detection, plus the offline fallback |
| `data/Track.kt` | Shuffle, sorting, album grouping and search (ported from the desktop version) |
| `playback/PlaybackService.kt` | Media3 `MediaSessionService`: background playback, notification, reshuffle at the end, error handling |
| `playback/Reporter.kt` | Reports start, progress, pause and stop to the server |
| `download/` | Download queue, worked off by one WorkManager job, two tracks at a time, retried when they fail |
| `ui/` | Compose screens: setup, library, now playing, settings |

## License

Apache License 2.0, same as the desktop version. See [LICENSE](LICENSE).
