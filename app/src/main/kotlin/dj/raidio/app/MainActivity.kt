package dj.raidio.app

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dj.raidio.core.*

/** The screens. Back leads to the [parent]. */
enum class Page(val title: String, val parent: Page? = null) {
    SHOW("rAIdio DJ"), STATIONS("Stations", SHOW), SETTINGS("Settings", SHOW),
    TASTE("Your taste", SETTINGS), SPOTIFY("Spotify", SETTINGS), ACCOUNT("AI account", SETTINGS), VOICE("Voice", SETTINGS), DJ("What the DJ says", SETTINGS),
    LISTENING("Your Spotify music", TASTE), LOOK("Look", SETTINGS), USAGE("Usage and log", SETTINGS),
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as App
        setContent {
            var theme by remember { mutableStateOf(app.settings.theme) }
            LaunchedEffect(theme) {
                WindowCompat.getInsetsController(window, window.decorView).run { isAppearanceLightStatusBars = !theme.dark; isAppearanceLightNavigationBars = !theme.dark }
            }
            MaterialTheme(theme.colors(this)) { Surface(Modifier.fillMaxSize()) { Root(app, this) { theme = it } } }
        }
    }
}

@Composable
private fun Root(app: App, activity: ComponentActivity, onTheme: (AppTheme) -> Unit) {
    var access by remember { mutableStateOf(app.spotify.hasAccess()) }
    var overlay by remember { mutableStateOf(app.spotify.canOpenSongs()) }
    LifecycleResumeEffect(Unit) {
        access = app.spotify.hasAccess(); overlay = app.spotify.canOpenSongs(); app.front = activity
        onPauseOrDispose { app.front = null }
    }
    val state by app.engine.state.collectAsStateWithLifecycle()
    // Without its official connection, Spotify cannot open a chosen song on a locked phone, so the screen stays on.
    val connected by app.remote.connected.collectAsStateWithLifecycle()
    val live = !connected && (state.phase == Phase.PLANNING || state.phase == Phase.ON_AIR)
    DisposableEffect(live) {
        if (live) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    var page by rememberSaveable { mutableStateOf(if (access && overlay && app.settings.apiKey.isNotBlank()) Page.SHOW else Page.SETTINGS) }
    val ready = access && overlay && app.settings.apiKey.isNotBlank()

    // The show starts whatever the answer is; without it only the notification is missing.
    var pending by remember { mutableStateOf<() -> Unit>({}) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { pending() }
    fun start(mood: String, genres: Set<Genre>, station: Station?) {
        pending = { app.startShow(activity, mood, genres, station) }
        if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS) else pending()
    }
    val actions = remember {
        ShowActions(
            request = { mood, genres -> if (app.engine.state.value.phase.running) app.changeMood(mood, genres) else start(mood, genres, null) },
            togglePause = app.engine::togglePause, skip = app.engine::skip,
            stop = { activity.startService(ShowService.intent(activity, ShowService.STOP)) }, save = app::saveStation,
        )
    }

    BackHandler(page != Page.SHOW) { page = page.parent ?: Page.SHOW }
    key(page) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp), Arrangement.spacedBy(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                page.parent?.let { IconButton({ page = it }) { Icon(painterResource(R.drawable.ic_back), "Back") } }
                Text(page.title, Modifier.weight(1f), fontSize = 28.sp, fontWeight = FontWeight.Bold)
                if (page == Page.SHOW) Row {
                    IconButton({ page = Page.STATIONS }) { Icon(painterResource(R.drawable.ic_stations), "Stations") }
                    IconButton({ page = Page.SETTINGS }) { Icon(painterResource(R.drawable.ic_settings), "Settings") }
                }
            }
            when (page) {
                Page.SHOW -> {
                    val check by app.spotifyCheck.collectAsStateWithLifecycle()
                    val stationId by app.stationId.collectAsStateWithLifecycle()
                    ShowScreen(state, ready, app.settings.mood, app.settings.moodGenres, app.settings.language, app.stations.station(stationId), check, app.settings.showSong, app.settings.showQueue, actions)
                }
                Page.STATIONS -> {
                    val library by app.stations.library.collectAsStateWithLifecycle()
                    StationsScreen(library, ready, { start(it.mood, it.genres, it); page = Page.SHOW }, { app.stations.delete(it.id) }, app.stations::clearRecent)
                }
                Page.SETTINGS -> SettingsHome(app, access, overlay) { page = it }
                Page.SPOTIFY -> SpotifySettings(app, activity, access, overlay)
                Page.TASTE -> TasteSettings(app) { page = it }
                Page.LISTENING -> ListeningSettings(app, activity) { page = it }
                Page.ACCOUNT -> AccountSettings(app)
                Page.VOICE -> VoiceSettings(app)
                Page.DJ -> DjSettings(app)
                Page.LOOK -> LookSettings(app, onTheme)
                Page.USAGE -> UsageSettings(app, activity)
            }
        }
    }
}
