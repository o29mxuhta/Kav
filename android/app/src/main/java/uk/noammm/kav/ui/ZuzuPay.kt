package uk.noammm.kav.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import uk.noammm.kav.Prefs

// Not a PayApp: that enum is only for providers backed by HopOn's links and ticket reader.
internal object ZuzuPay {
    private const val PACKAGE = "il.idf.zuzu"
    var selected by mutableStateOf(false)
        private set

    fun refresh(ctx: Context) { selected = Prefs.payWithZuzu(ctx) }
    fun label() = T("Zuzu", "זוזו")
    fun openLabel() = T("Open Zuzu", "פתיחת זוזו")

    // Called only from a Pay tap. Android supplies the launcher intent; no trip data, action URL, or extras are added.
    fun open(ctx: Context) {
        val opened = try {
            val launch = ctx.packageManager.getLaunchIntentForPackage(PACKAGE)
            if (launch == null) false else { ctx.startActivity(launch); true }
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (!opened) Toast.makeText(ctx, T("Couldn't open Zuzu. Check that the app is installed.",
            "לא ניתן לפתוח את זוזו. בדקו שהאפליקציה מותקנת."), Toast.LENGTH_LONG).show()
    }
}

// No fallback from Zuzu to a different provider, even if the installed app can't be opened.
internal inline fun routePayTap(useZuzu: Boolean, zuzu: () -> Unit, standard: () -> Unit) {
    if (useZuzu) zuzu() else standard()
}
