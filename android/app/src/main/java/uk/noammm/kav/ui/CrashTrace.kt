package uk.noammm.kav.ui

import android.content.Context
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import java.io.File

// The fork's crash reporter (fork only, while the reorder crash is hunted): a crash Kav itself didn't catch is kept on
// the phone, and the next start offers it here so it can be copied and sent, instead of the crash leaving no trace.
internal object CrashTrace {
    private fun file(ctx: Context) = File(ctx.filesDir, "pending-crash.txt")

    fun install(ctx: Context) {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        if (before is Handler) return
        Thread.setDefaultUncaughtExceptionHandler(Handler(ctx.applicationContext, before))
    }

    private class Handler(private val app: Context, private val next: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            runCatching { file(app).writeText(t.name + "\n" + android.util.Log.getStackTraceString(e)) }
            next?.uncaughtException(t, e) ?: android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    fun pending(ctx: Context): String? =
        runCatching { file(ctx).takeIf { it.exists() }?.readText() }.getOrNull()?.takeIf { it.isNotBlank() }

    fun clear(ctx: Context) { runCatching { file(ctx).delete() } }
}

// Over Home at the start after a crash: the trace, with copying it for sending a tap away.
@Composable
internal fun CrashTraceOffer(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    var trace by remember { mutableStateOf(CrashTrace.pending(ctx)) }
    content()
    val shown = trace ?: return
    BottomSheet({ trace = null }, scrolls = true) { close ->
        SheetHeader(
            T("Kav crashed last time", "Kav קרסה בפעם הקודמת"), { close { trace = null } },
            subtitle = T("Copy this and send it over", "מעתיקים את זה ושולחים"),
        )
        Text(shown, style = K.type.subhead, color = K.textSecondary, modifier = Modifier.padding(K.gap4))
        val clipboard = LocalClipboardManager.current
        ListRow(T("Copy the report", "העתקת הדיווח"), onClick = {
            clipboard.setText(AnnotatedString(shown))
            CrashTrace.clear(ctx)
            trace = null
        })
        ListRow(T("Close without copying", "סגירה בלי להעתיק"), chevron = false, onClick = {
            CrashTrace.clear(ctx)
            trace = null
        })
    }
}
