package dj.raidio.app

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.spotify.sdk.android.auth.*
import dj.raidio.core.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h850dp-xhdpi")
class ScreensTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private fun picture(name: String) = rule.runOnIdle {
        val view = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun back() = rule.onNodeWithContentDescription("Back").performClick()

    private fun show(theme: AppTheme, content: @Composable () -> Unit) = rule.runOnUiThread {
        rule.activity.setContent {
            MaterialTheme(theme.colors(rule.activity)) { Surface(Modifier.fillMaxSize()) { Column(Modifier.padding(20.dp), Arrangement.spacedBy(16.dp)) { content() } } }
        }
    }

    @Test fun `first start shows setup and the show stays locked until it is done`() {
        rule.onNodeWithText("Add your OpenRouter key").assertIsDisplayed()
        // All topics fit on one screen.
        rule.onNodeWithText("Usage and log").assertIsDisplayed()
        rule.onNodeWithText("Your taste").performClick()
        rule.onNodeWithText("Play more (0)").performClick()
        rule.onNodeWithText("Techno").performClick()
        rule.onNodeWithText("Indie").performClick()
        rule.onNodeWithText("Play more (2)").assertExists()
        rule.onNodeWithText("Avoid (0)").performClick()
        rule.onNodeWithText("Techno").performClick()
        rule.onNodeWithText("Schlager").performClick()
        rule.onNodeWithText("Play more (1)").assertExists()
        rule.onNodeWithText("In your own words").assertIsDisplayed()
        picture("taste")
        back()
        rule.onNodeWithText("1 liked · 2 avoided").assertIsDisplayed()
        rule.onNodeWithText("What the DJ says").performClick()
        rule.onNodeWithText("Weather").performClick()
        rule.onNodeWithText("City for the weather").assertExists()
        picture("dj")
        back()
        rule.onNodeWithText("Classic radio · 1 topic").assertIsDisplayed()
        rule.onNodeWithText("Voice").performClick()
        rule.onNodeWithText("Test voice").assertExists()
        picture("voice")
        back()
        rule.onNodeWithText("Usage and log").performClick()
        rule.onNodeWithText("Copy log").assertExists()
        back()
        rule.onNodeWithText("Look").performClick()
        rule.onNodeWithText("Neon").performClick()
        back()
        picture("settings")
        back()
        rule.onNodeWithText("What are you in the mood for?").performTextInput("90s road trip")
        rule.onNodeWithContentDescription("Send").assertIsNotEnabled()
        picture("setup")
        rule.onNodeWithContentDescription("Stations").performClick()
        rule.onNodeWithText("No saved stations yet", substring = true).assertExists()
    }

    @Test fun `Spotify connection explains what is missing`() {
        rule.onNodeWithText("Spotify").performClick()
        rule.onNodeWithText("Notification access").assertExists()
        rule.onNodeWithText("Connect Spotify").assertDoesNotExist()
        rule.onNodeWithText("Spotify Client ID").performScrollTo().performTextInput("0123456789abcdef")
        rule.onNodeWithText("raidio-dj://callback").assertExists()
        rule.onNodeWithText("dj.raidio.app").assertExists()
        rule.onNodeWithText("Connect Spotify").performScrollTo().performClick()
        rule.waitUntil(8_000) { rule.onAllNodesWithText("Spotify is not installed").fetchSemanticsNodes().isNotEmpty() }
        picture("connect")
    }

    @Test fun `Spotify login page opens with our redirect`() {
        val activity = rule.activity
        val request = AuthorizationRequest.Builder("0123456789abcdef", AuthorizationResponse.Type.TOKEN, SpotifyRemote.REDIRECT_URI).setScopes(arrayOf("app-remote-control")).build()
        val redirect = ComponentName(activity, "com.spotify.sdk.android.auth.browser.RedirectUriReceiverActivity")
        assertEquals(redirect, Intent(Intent.ACTION_VIEW, Uri.parse(SpotifyRemote.REDIRECT_URI)).setPackage(activity.packageName).resolveActivity(activity.packageManager))
        val intent = AuthorizationClient.createLoginActivityIntent(activity, request)
        val login = Robolectric.buildActivity(LoginActivity::class.java, intent)
        shadowOf(login.get()).setCallingActivity(activity.componentName)
        login.create()
        val opened = generateSequence { shadowOf(activity.application).nextStartedActivity }.firstOrNull { it.data?.host == "accounts.spotify.com" }
        assertEquals(SpotifyRemote.REDIRECT_URI, opened?.data?.getQueryParameter("redirect_uri"))
        assertEquals("app-remote-control", opened?.data?.getQueryParameter("scope"))
    }

    @Test fun `genres can be added to the request or stand alone`() {
        val sent = mutableListOf<Pair<String, Set<Genre>>>()
        show(AppTheme.AMBER) { ShowScreen(ShowState(), true, "", emptySet(), Language.ENGLISH, null, null, false, false, ShowActions(request = { m, g -> sent += m to g })) }
        rule.onNodeWithText("Techno").assertDoesNotExist()
        rule.onNodeWithText("Add genres").performClick()
        picture("genres")
        rule.onNodeWithText("House").performClick()
        rule.onNodeWithText("Jazz").performClick()
        rule.onNodeWithContentDescription("Send").performClick()
        rule.onNodeWithText("Techno").assertDoesNotExist()
        rule.onNodeWithText("House").performClick()
        rule.onNodeWithText("What are you in the mood for?").performTextInput("chill")
        rule.onNodeWithContentDescription("Send").performClick()
        picture("genres-chosen")
        assertEquals(listOf("" to setOf(Genre.HOUSE, Genre.JAZZ), "chill" to setOf(Genre.JAZZ)), sent)
    }

    @Test fun `pulled music is shown and can be deleted`() {
        val app = rule.activity.application as App
        app.settings.spotifyClientId = "0123456789abcdef"
        app.listening.value = Listening(List(1234) { Heard("Song $it", listOf("Band ${it % 30}")) }, List(50) { Heard("Top $it", listOf("Toto")) }, at = 1_800_000_000_000)
        show(AppTheme.AMBER) { ListeningSettings(app, rule.activity) {} }
        rule.onNodeWithText("Refresh").assertIsEnabled()
        rule.onNodeWithText("Your top artists: Toto", substring = true).assertExists()
        picture("listening")
        rule.onNodeWithText("Delete list").performClick()
        rule.onNodeWithText("Pull from Spotify").assertExists()
    }

    @Test fun `running show can be skipped and saved`() {
        val songs = listOf(Song("Wonderwall", "Oasis"), Song("Mr. Jones", "Counting Crows"))
        val state = ShowState(Phase.ON_AIR, "90s road trip", Song("Africa", "Toto"), songs, speaking = true)
        var skipped = 0
        var saved = ""
        val actions = ShowActions(skip = { skipped++ }, save = { saved = it })
        show(AppTheme.AMBER) { ShowScreen(state, true, state.mood, emptySet(), Language.ENGLISH, null, null, false, false, actions) }
        rule.onNodeWithText("Africa").assertDoesNotExist()
        rule.onNodeWithText("DJ is talking").assertExists()
        picture("show")
        rule.onNodeWithContentDescription("Next song").performClick()
        rule.onNodeWithContentDescription("Save as station").performClick()
        rule.onNodeWithText("Save").performClick()
        assertEquals(1, skipped)
        assertEquals("90s road trip", saved)
        show(AppTheme.PAPER) { ShowScreen(state, true, state.mood, emptySet(), Language.ENGLISH, null, null, true, true, actions) }
        rule.onNodeWithText("Africa").assertExists()
        rule.onNodeWithText("Mr. Jones – Counting Crows").assertExists()
        picture("show-details")
    }

    @Test fun `saved stations show their history and can be played`() {
        val station = Station("Road trip", "90s road trip", 3, Language.GERMAN, "m", "v", played = listOf(Played("Africa", "Toto", 1_800_000_000_000)))
        var played: Station? = null
        show(AppTheme.MIDNIGHT) { StationsScreen(Library(listOf(station), station.played), true, { played = it }, {}, {}) }
        rule.onNodeWithText("History").performClick()
        picture("stations")
        rule.onAllNodesWithText("Africa – Toto").assertCountEquals(2)
        rule.onNodeWithText("Play").performClick()
        assertEquals(station, played)
    }
}
