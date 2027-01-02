# rAIdio DJ

An Android radio DJ. Tell it your mood ("90s road trip", "songs like Africa by Toto"). A language model picks the songs, your installed Spotify app plays them, and an AI voice talks over the intros and stops as the singing starts.

Without setup at Spotify, it opens each song in Spotify by its link, which it finds through [ListenBrainz](https://listenbrainz.org), and follows playback through Android's media sessions. Android lowers the music while the DJ speaks.

While rAIdio DJ is open, the screen stays on and a still image hides Spotify at each song change. If you are in another app, Spotify comes to the front. On a locked phone Spotify cannot open a chosen song, so the current song plays to its end and the set continues after unlocking.

## Locked phone (optional)

With Spotify Premium and a Client ID, the app uses Spotify's official [App Remote SDK](https://github.com/spotify/android-sdk) instead. Songs can then start with the phone locked, and Spotify stays in the background. The next song is also put in Spotify's queue half a minute early.

Enter the Client ID under **Settings → Spotify**, add the three values shown there to that app in the [Spotify dashboard](https://developer.spotify.com/dashboard), then tap **Connect Spotify** and **Test queue**. An existing Client ID may be shared with another app. The SDK in `app/libs` is under the Apache License 2.0.

## Install

1. On your phone, open this repository's **Releases** page, download `raidio-dj.apk` and install it.
2. Install Spotify and sign in.
3. In the app, open **Settings**. Steps that are still missing are marked **To do**:
   - Turn on **notification access**. Android requires it for controlling another player; the app does not read notifications. If the switch is blocked, open **App info**, tap **⋮**, then **Allow restricted settings**.
   - Allow **Appear over other apps**, so songs can be opened in Spotify.
   - Enter an [OpenRouter](https://openrouter.ai/keys) API key. It is stored unencrypted in the app's private storage and excluded from backups, so set a spending limit on the key.
   - Choose a voice: the free one built into your phone, or a cloud voice from about $0.01 to $0.40 per hour of radio.
   - Run **Test voice** and **Test Spotify**.

## How a break is timed

[LRCLIB](https://lrclib.net) lyrics give the moment the singing starts. The DJ starts over the end of the previous song, the new song comes in underneath, and the talk ends before the singing. Without timed lyrics, the app assumes a 5-second intro. Facts come from Wikipedia, and the model is told not to state others. Optional topics use Open-Meteo for weather, BBC headlines for news and Wikipedia for "on this day".

## Your taste

Under **Settings → Your taste**, choose genres to avoid or to play more, and add anything else in your own words. It counts for every show, but a request for a show comes first.

**Your Spotify music** on that page reads your liked songs, your most played songs and recent plays from Spotify into a file on the phone. It needs a Client ID. The list is never given to the AI, because Spotify does not allow that. The app only uses it to choose among the songs the AI has suggested.

## Stations

Tap the star during a show to save it as a station: request, voice, language, talk level, topics and the songs played. A station does not repeat its last 100 songs. Everything is stored only on the phone.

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
