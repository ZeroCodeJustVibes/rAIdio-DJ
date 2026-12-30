package dj.raidio.app

import android.content.Context
import android.os.Build
import androidx.compose.material3.*
import androidx.compose.ui.graphics.Color

enum class AppTheme(val label: String, val dark: Boolean = true) {
    AMBER("Late night"), MIDNIGHT("Midnight blue"), NEON("Neon"), FOREST("Forest"), PAPER("Daylight", dark = false), PHONE("Phone colours");

    val available get() = this != PHONE || Build.VERSION.SDK_INT >= 31

    fun colors(context: Context): ColorScheme = when (this) {
        AMBER -> scheme(0xFFFFB454, 0xFF2A1800, 0xFF17120E, 0xFF2B211A, 0xFF4A3420, 0xFFF4E9DD, 0xFFCDBBA9)
        MIDNIGHT -> scheme(0xFF8AB8FF, 0xFF00224D, 0xFF0B1220, 0xFF172238, 0xFF233556, 0xFFE4ECFA, 0xFFA9B8D1)
        NEON -> scheme(0xFFFF6AD5, 0xFF3D0030, 0xFF140B24, 0xFF24163D, 0xFF3C2466, 0xFFF3E8FF, 0xFFBFAEDB)
        FOREST -> scheme(0xFF8FD6A0, 0xFF00391A, 0xFF0E1611, 0xFF1B2820, 0xFF29402F, 0xFFE3EFE5, 0xFFACC0B1)
        PAPER -> scheme(0xFFA3480B, 0xFFFFFFFF, 0xFFFBF6EF, 0xFFF0E6D8, 0xFFFFDCC2, 0xFF241A12, 0xFF655648)
        PHONE -> if (Build.VERSION.SDK_INT >= 31) dynamicDarkColorScheme(context) else AMBER.colors(context)
    }

    private fun scheme(primary: Long, onPrimary: Long, back: Long, card: Long, soft: Long, text: Long, muted: Long): ColorScheme =
        (if (dark) darkColorScheme() else lightColorScheme()).copy(
            primary = Color(primary), onPrimary = Color(onPrimary), background = Color(back), surface = Color(back), surfaceVariant = Color(card),
            surfaceContainerLow = Color(card), surfaceContainer = Color(card), surfaceContainerHigh = Color(card), surfaceContainerHighest = Color(card),
            secondaryContainer = Color(soft), onSecondaryContainer = Color(text), onBackground = Color(text), onSurface = Color(text), onSurfaceVariant = Color(muted),
        )
}
