# rAIdio DJ

An Android radio DJ. Tell it your mood ("90s road trip", "songs like Africa by Toto"). A language model picks the songs, your installed Spotify app plays them, and an AI voice talks over the intros and stops as the singing starts.

It does not use Spotify's developer API. It opens each song in Spotify by its link, which it finds through [ListenBrainz](https://listenbrainz.org), and follows playback through Android's media sessions. Android lowers the music while the DJ speaks.

Spotify briefly comes to the front at each song change and cannot start a song on a locked phone, so keep rAIdio DJ open: the screen stays on during a show.

## Install

1. On your phone, open this repository's **Releases** page, download `raidio-dj.apk` and install it.
2. Install Spotify and sign in.
3. In the app, open **Settings**:
   - Turn on **notification access**. Android requires it for controlling another player; the app does not read notifications. If the switch is blocked, open **App info**, tap **⋮**, then **Allow restricted settings**.
   - Allow **Appear over other apps**, so songs can be opened in Spotify.
   - Enter an [OpenRouter](https://openrouter.ai/keys) API key. It is stored unencrypted in the app's private storage and excluded from backups, so set a spending limit on the key.
   - Choose a voice: the free one built into your phone, or a cloud voice from about $0.01 to $0.40 per hour of radio.
   - Run **Test voice** and **Test Spotify**.

## How a break is timed

[LRCLIB](https://lrclib.net) lyrics give the moment the singing starts. A talk that fits in the intro is spoken inside it. A longer one begins over the end of the previous song. Without timed lyrics, the app assumes a 5-second intro. Facts come from Wikipedia, and the model is told not to state others.

## Signed updates

Without a fixed signing key, every CI build has a different signature and Android refuses to update over the old one. Create a key once and keep a backup:

```sh
keytool -genkeypair -keystore release.jks -alias raidio -keyalg RSA -keysize 4096 -validity 10000 -dname CN=raidio
base64 -w0 release.jks
```

Add two repository secrets under **Settings → Secrets and variables → Actions**: `KEYSTORE_BASE64` (the output above) and `KEYSTORE_PASSWORD`. If the keystore holds several keys, also set `KEY_ALIAS`; if the key has its own password, set `KEY_PASSWORD`.

## Development

- `core/`: song picks, talk timing and the show loop, in plain Kotlin. Test without an Android SDK: `./gradlew -PcoreOnly :core:test`
- `app/`: Spotify control, voice playback and the interface. Build: `./gradlew :app:assembleDebug`

Every push is tested and built by GitHub Actions. Pushes to the default branch also publish a release.
