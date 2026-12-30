package dj.raidio.app

import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import com.spotify.android.appremote.api.ConnectionParams
import com.spotify.android.appremote.api.Connector
import com.spotify.android.appremote.api.PlayerApi
import com.spotify.android.appremote.api.SpotifyAppRemote
import com.spotify.android.appremote.api.error.*
import com.spotify.protocol.client.CallResult
import com.spotify.protocol.types.PlayerState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.security.MessageDigest

/** Spotify's official connection to its app. It needs a Client ID, and can start and queue songs on a locked phone. */
class SpotifyRemote(private val app: App, private val log: (String) -> Unit) {
    private var remote: SpotifyAppRemote? = null
    private val turn = Mutex()
    private var failedAt = 0L
    private val _connected = MutableStateFlow(false)
    val connected = _connected.asStateFlow()

    fun wanted() = app.settings.spotifyClientId.isNotEmpty()

    fun isConnected() = wanted() && remote?.isConnected == true

    /** Connects without bothering the listener. After a failure it waits a while before trying again. */
    suspend fun ready(): Boolean {
        if (!wanted()) return false
        if (isConnected()) return true
        if (failedAt != 0L && SystemClock.elapsedRealtime() - failedAt < RETRY_MS) return false
        return try {
            connect(ask = false); true
        } catch (e: IOException) {
            log("Spotify connection: ${e.message}"); false
        }
    }

    /** Connects, and lets Spotify [ask] for approval if it has not been given yet. */
    suspend fun connect(ask: Boolean) = turn.withLock {
        if (isConnected()) return@withLock
        val result = CompletableDeferred<SpotifyAppRemote>()
        try {
            withContext(Dispatchers.Main) {
                val params = ConnectionParams.Builder(app.settings.spotifyClientId).setRedirectUri(REDIRECT_URI).showAuthView(ask).build()
                SpotifyAppRemote.connect(app, params, object : Connector.ConnectionListener {
                    override fun onConnected(r: SpotifyAppRemote) {
                        // Too late: nobody is waiting for this connection any more.
                        if (!result.complete(r)) SpotifyAppRemote.disconnect(r)
                    }
                    // Also reports a connection that is lost later.
                    override fun onFailure(e: Throwable) {
                        if (!result.completeExceptionally(e) && remote?.isConnected != true) {
                            if (_connected.value) log("Spotify connection lost: ${reason(e)}")
                            _connected.value = false
                        }
                    }
                })
            }
            remote = withTimeout(if (ask) 120_000 else 6_000) { result.await() }
            failedAt = 0
            _connected.value = true
            log("Connected to Spotify")
        } catch (e: Throwable) {
            result.cancel()
            failedAt = SystemClock.elapsedRealtime()
            if (e is TimeoutCancellationException) throw IOException("Spotify did not answer")
            if (e is CancellationException) throw e
            throw IOException(reason(e), e)
        }
    }

    fun disconnect() {
        remote?.let(SpotifyAppRemote::disconnect)
        remote = null
        failedAt = 0
        _connected.value = false
    }

    suspend fun play(id: String) = send("play") { it.play("spotify:track:$id") }
    suspend fun queue(id: String) = send("queue") { it.queue("spotify:track:$id") }
    suspend fun next() = send("next") { it.skipNext() }
    suspend fun seek(ms: Long) = send("seek") { it.seekTo(ms) }

    /** The link of the song that is on, as Spotify names it. */
    suspend fun current(): String? = call<PlayerState> { it.playerState }.getOrNull()?.track?.uri

    private suspend fun send(what: String, command: (PlayerApi) -> CallResult<*>): Boolean {
        val result = call(command)
        result.exceptionOrNull()?.let {
            log("Spotify refused \"$what\": ${it.message ?: it.javaClass.simpleName}")
            // A connection that does not answer is of no use; the next song opens a new one.
            if (it is IOException) disconnect()
        }
        return result.isSuccess
    }

    private suspend fun <T> call(command: (PlayerApi) -> CallResult<out T>): Result<T> {
        val r = remote?.takeIf { it.isConnected } ?: return Result.failure(IOException("not connected"))
        val answer = CompletableDeferred<T>()
        return try {
            withContext(Dispatchers.Main) {
                @Suppress("UNCHECKED_CAST")
                (command(r.playerApi) as CallResult<T>).setResultCallback { answer.complete(it) }.setErrorCallback { answer.completeExceptionally(it) }
            }
            Result.success(withTimeoutOrNull(4_000) { answer.await() } ?: throw IOException("no answer"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    /** The fingerprint of the key this build is signed with, as Spotify's dashboard wants it. */
    fun fingerprint(): String? {
        if (Build.VERSION.SDK_INT < 28) return null
        val signer = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo?.apkContentsSigners?.firstOrNull() ?: return null
        return MessageDigest.getInstance("SHA-1").digest(signer.toByteArray()).joinToString(":") { "%02X".format(it) }
    }

    private fun reason(e: Throwable) = when (e) {
        is CouldNotFindSpotifyApp -> "Spotify is not installed"
        is NotLoggedInException -> "Sign in to the Spotify app first"
        is OfflineModeException -> "Turn off offline mode in Spotify"
        is UserNotAuthorizedException -> "Spotify access is not approved. Tap Connect Spotify in Settings. (${e.message})"
        is AuthenticationFailedException -> "Spotify does not accept this app. Check the Client ID and the three entries in your Spotify dashboard. (${e.message})"
        is UnsupportedFeatureVersionException -> "Update the Spotify app"
        is SpotifyDisconnectedException, is SpotifyConnectionTerminatedException -> "Spotify closed the connection"
        else -> e.message ?: e.javaClass.simpleName
    }

    companion object {
        const val REDIRECT_URI = "raidio-dj://callback"
        private const val RETRY_MS = 30_000L
    }
}
