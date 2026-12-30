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

private enum class Page(val title: String) { SHOW("rAIdio DJ"), STATIONS("Stations"), SETTINGS("Settings") }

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
    var page by remember { mutableStateOf(if (access && overlay && app.settings.apiKey.isNotBlank()) Page.SHOW else Page.SETTINGS) }
    val ready = access && overlay && app.settings.apiKey.isNotBlank()

    // The show starts whatever the answer is; without it only the notification is missing.
    var pending by remember { mutableStateOf<() -> Unit>({}) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { pending() }
    fun start(mood: String, station: Station?) {
        pending = { app.startShow(activity, mood, station) }
        if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS) else pending()
    }
    val actions = remember {
        ShowActions(
            request = { mood -> if (app.engine.state.value.phase.running) app.changeMood(mood) else start(mood, null) },
            togglePause = app.engine::togglePause, skip = app.engine::skip,
            stop = { activity.startService(ShowService.intent(activity, ShowService.STOP)) }, save = app::saveStation,
        )
    }

    BackHandler(page != Page.SHOW) { page = Page.SHOW }
    key(page) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp), Arrangement.spacedBy(16.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text(page.title, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                if (page == Page.SHOW) Row {
                    IconButton({ page = Page.STATIONS }) { Icon(painterResource(R.drawable.ic_stations), "Stations") }
                    IconButton({ page = Page.SETTINGS }) { Icon(painterResource(R.drawable.ic_settings), "Settings") }
                } else TextButton({ page = Page.SHOW }) { Text("Done") }
            }
            when (page) {
                Page.SHOW -> {
                    val check by app.spotifyCheck.collectAsStateWithLifecycle()
                    val stationId by app.stationId.collectAsStateWithLifecycle()
                    ShowScreen(state, ready, app.settings.mood, app.settings.language, app.stations.station(stationId), check, app.settings.showSong, app.settings.showQueue, actions)
                }
                Page.STATIONS -> {
                    val library by app.stations.library.collectAsStateWithLifecycle()
                    StationsScreen(library, ready, { start(it.mood, it); page = Page.SHOW }, { app.stations.delete(it.id) }, app.stations::clearRecent)
                }
                Page.SETTINGS -> SettingsScreen(app, activity, access, overlay, onTheme)
            }
        }
    }
}
