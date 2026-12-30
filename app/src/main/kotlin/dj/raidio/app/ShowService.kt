package dj.raidio.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.*

/** Keeps the show running with the screen off. */
class ShowService : Service() {
    private val scope = MainScope()
    private var show: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val app get() = application as App

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> {
                foreground()
                val previous = show
                show = scope.launch {
                    previous?.cancelAndJoin()
                    val updates = launch { app.engine.state.collect { manager().notify(ID, notification()) } }
                    app.engine.run(intent.getStringExtra(MOOD).orEmpty(), app.stationHistory())
                    updates.cancel()
                    stopSelf()
                }
            }
            SKIP -> app.engine.skip()
            STOP -> { app.spotify.pause(); stopSelf() }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun foreground() {
        manager().createNotificationChannel(NotificationChannel(CHANNEL, "On air", NotificationManager.IMPORTANCE_LOW))
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(ID, notification())
        if (wakeLock == null) wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "raidio:show").apply { acquire(12 * 60 * 60 * 1000L) }
    }

    private fun manager() = getSystemService(NotificationManager::class.java)

    private fun action(name: String, label: String) = Notification.Action.Builder(null, label,
        PendingIntent.getService(this, name.hashCode(), intent(this, name), PendingIntent.FLAG_IMMUTABLE)).build()

    private fun notification(): Notification {
        val s = app.engine.state.value
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_mic).setOngoing(true)
            .setContentTitle(s.current?.let { "${it.title} – ${it.artist}" } ?: "rAIdio DJ")
            .setContentText(s.message.ifEmpty { s.mood })
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(action(SKIP, "Skip")).addAction(action(STOP, "Stop")).build()
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    companion object {
        const val START = "start"; const val SKIP = "skip"; const val STOP = "stop"; const val MOOD = "mood"
        private const val CHANNEL = "show"
        private const val ID = 1
        fun intent(c: Context, action: String) = Intent(c, ShowService::class.java).setAction(action)
    }
}
