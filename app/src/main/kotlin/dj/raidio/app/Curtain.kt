package dj.raidio.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.PixelCopy
import android.view.WindowManager
import android.widget.ImageView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Keeps a picture of our own screen on top while Spotify opens a song underneath. */
class Curtain(private val app: App) {
    suspend fun <T> hide(activity: Activity, block: suspend () -> T): T {
        val picture = if (Settings.canDrawOverlays(app)) capture(activity) else null
        if (picture == null) return block()
        val manager = app.getSystemService(WindowManager::class.java)
        val view = ImageView(app).apply { setImageBitmap(picture); scaleType = ImageView.ScaleType.FIT_XY }
        val up = try {
            manager.addView(view, layout()); true
        } catch (e: RuntimeException) {
            app.note("Could not cover Spotify: ${e.message}"); false
        }
        try {
            if (up) delay(60) // Until it is really drawn.
            return block().also {
                if (up) { withTimeoutOrNull(1_500) { while (app.front == null) delay(30) }; delay(200) }
            }
        } finally {
            if (up) manager.removeView(view)
        }
    }

    private suspend fun capture(activity: Activity): Bitmap? {
        val view = activity.window.decorView
        if (view.width == 0 || view.height == 0) return null
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val done = CompletableDeferred<Boolean>()
        return try {
            PixelCopy.request(activity.window, bitmap, { done.complete(it == PixelCopy.SUCCESS) }, Handler(Looper.getMainLooper()))
            bitmap.takeIf { withTimeoutOrNull(300) { done.await() } == true }
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun layout() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.OPAQUE,
    ).apply {
        if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
    }
}
