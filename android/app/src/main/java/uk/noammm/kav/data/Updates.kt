package uk.noammm.kav.data

import uk.noammm.kav.ui.T
import uk.noammm.kav.ui.megabytes
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object Updates {
    const val OWNER = "ImNoammm"
    const val REPO = "kav"
    // Where this fork's builds are updated from: the fork's own releases, not Noam's (whose official builds carry another
    // signing key, so they would not install over a fork build). Map packs and the timetable still come from OWNER/REPO.
    const val UPDATE_OWNER = "o29mxuhta"
    const val UPDATE_REPO = "Kav"
    const val PAGE = "https://github.com/$UPDATE_OWNER/$UPDATE_REPO/releases"

    class Release(
        val version: String,
        val name: String,
        val notes: String,
        val apkUrl: String?,
        val apkBytes: Long,
        val pageUrl: String,
        val apkSha256: String? = null,
    )

    fun installedVersion(ctx: Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "0"

    // The fork's newest build: of its releases, the newest by number among those not drafts, tagged as a fork build
    // ("-fork.") and with an APK. Its builds are pre-releases, which GitHub's own "latest" leaves out, so the list is read.
    fun latest(): Release {
        val c = (RiderProxy.open(URL("https://api.github.com/repos/$UPDATE_OWNER/$UPDATE_REPO/releases?per_page=30")) as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 15_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "Kav")
        }
        val code = c.responseCode
        if (code != 200) throw RuntimeException("GitHub HTTP $code")
        // The fork's newest build: of its releases, the newest by number among those not drafts, tagged as a fork build
        // ("-fork.") and with an APK. Its builds are pre-releases, which GitHub's own "latest" leaves out, so the list is read.
        val list = org.json.JSONArray(c.inputStream.use { String(it.readBytes(), Charsets.UTF_8) })
        var best: JSONObject? = null
        var bestApk: JSONObject? = null
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (o.optBoolean("draft")) continue
            val tag = o.optString("tag_name")
            if (!tag.contains("-fork.")) continue
            val assets = o.optJSONArray("assets")
            val names = (0 until (assets?.length() ?: 0)).map { assets!!.optJSONObject(it)?.optString("name").orEmpty() }
            val at = apkAt(names, tag.removePrefix("v").removePrefix("V"))
            if (at < 0) continue
            if (best == null || isNewer(tag.removePrefix("v").removePrefix("V"), best.optString("tag_name").removePrefix("v").removePrefix("V"))) {
                best = o; bestApk = assets?.optJSONObject(at)
            }
        }
        val o = best ?: throw RuntimeException("No fork release with an APK")
        val apk = bestApk
        return Release(
            version = o.optString("tag_name").removePrefix("v").removePrefix("V"),
            name = o.optString("name"),
            notes = o.optString("body"),
            apkUrl = apk?.optString("browser_download_url")?.takeIf { it.isNotBlank() },
            apkBytes = apk?.optLong("size") ?: -1L,
            pageUrl = o.optString("html_url").ifBlank { PAGE },
            apkSha256 = apk?.optString("digest")?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase(),
        )
    }

    // Which of a release's files is Kav: the one named for the version (kav-5.3.apk), so another .apk beside it is never
    // taken for Kav; in a release with none so named, the first .apk. -1 when there is none.
    internal fun apkAt(names: List<String>, version: String): Int =
        names.indexOfFirst { it.equals("kav-$version.apk", ignoreCase = true) }.takeIf { it >= 0 }
            ?: names.indexOfFirst { it.endsWith(".apk", ignoreCase = true) }

    // The newest release GitHub named, kept on the phone for the background check's download (Checks) and for an opening
    // with no connection. The background check asks GitHub at most once a day.
    private const val DAY_MS = 24 * 3600_000L

    private fun storeFile(ctx: Context) = File(ctx.filesDir, "release.json")

    fun stored(ctx: Context): Release? = runCatching { fromJson(JSONObject(storeFile(ctx).readText())) }.getOrNull()

    fun store(ctx: Context, release: Release) = storeFile(ctx).writeText(toJson(release).toString())

    // GitHub's newest release when the last answer is a day old, or there's none yet; null when it isn't time. Blocks,
    // so off the main thread.
    fun checkIfDue(ctx: Context): Release? =
        if (!due(storeFile(ctx).lastModified(), System.currentTimeMillis())) null else latest().also { store(ctx, it) }

    // A clock set back counts as due too, rather than waiting for it to catch up.
    internal fun due(checkedAt: Long, now: Long) = now - checkedAt >= DAY_MS || checkedAt > now

    internal fun toJson(r: Release): JSONObject = JSONObject().put("version", r.version).put("name", r.name).put("notes", r.notes)
        .put("apkUrl", r.apkUrl).put("apkBytes", r.apkBytes).put("pageUrl", r.pageUrl).put("apkSha256", r.apkSha256)

    internal fun fromJson(o: JSONObject) = Release(
        o.getString("version"), o.optString("name"), o.optString("notes"), o.optString("apkUrl").ifBlank { null },
        o.optLong("apkBytes", -1L), o.optString("pageUrl").ifBlank { PAGE }, o.optString("apkSha256").ifBlank { null },
    )

    fun isNewer(remote: String, installed: String): Boolean {
        val remoteFork = forkSegments(remote)
        val installedFork = forkSegments(installed)
        val bothForks = remoteFork != null && installedFork != null
        val a = if (bothForks) requireNotNull(remoteFork) else segments(remote)
        val b = if (bothForks) requireNotNull(installedFork) else segments(installed)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    // Keep the fork counter in the fourth slot even for older tags without a patch number.
    // Otherwise 5.4-fork.9 looks like upstream 5.4.9 and sorts ahead of 5.4.1-fork.10.
    private val forkVersion = Regex("""^(\d+)\.(\d+)(?:\.(\d+))?-fork\.(\d+)(?:-[a-z][a-z0-9-]*)?$""")

    private fun forkSegments(v: String): List<Int>? = forkVersion.matchEntire(v)?.groupValues
        ?.drop(1)?.map { it.toIntOrNull() ?: 0 }

    private fun segments(v: String): List<Int> =
        Regex("\\d+").findAll(v).map { it.value.toIntOrNull() ?: 0 }.toList()

    private fun dir(ctx: Context) = File(ctx.cacheDir, "updates").apply { mkdirs() }

    fun download(ctx: Context, release: Release, onProgress: (Long, Long) -> Unit): File {
        val url = release.apkUrl ?: throw Said("This release has no APK attached", "לגרסה הזו לא מצורף קובץ APK")
        val file = File(dir(ctx), "kav-${release.version}.apk")
        if (file.exists() && release.apkBytes > 0 && file.length() == release.apkBytes) {
            onProgress(file.length(), file.length()); return file
        }
        dir(ctx).listFiles()?.forEach { if (it != file) it.delete() }
        val part = File(file.path + ".part")
        var c = RiderProxy.open(URL(url)) as HttpURLConnection
        c.instanceFollowRedirects = true
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "Kav")
        var hops = 0
        while (c.responseCode in 300..399 && hops < 5) {
            val next = c.getHeaderField("Location") ?: break
            c.disconnect()
            c = RiderProxy.open(URL(URL(url), next)) as HttpURLConnection
            c.connectTimeout = 15_000; c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", "Kav")
            hops++
        }
        if (c.responseCode != 200) throw Said("Download HTTP ${c.responseCode}", "הורדה נכשלה, שגיאת HTTP ${c.responseCode}")
        val total = if (release.apkBytes > 0) release.apkBytes else c.contentLengthLong
        c.inputStream.use { input ->
            part.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var done = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    onProgress(done, total)
                }
            }
        }
        if (total > 0 && part.length() != total) {
            val got = part.length()
            part.delete()
            throw Said("Interrupted at ${got / (1 shl 20)} MB, try again", "ההורדה נקטעה אחרי ${megabytes(got / (1 shl 20))}, נסו שוב")
        }
        if (!part.renameTo(file)) throw Said("Could not keep the download", "לא ניתן היה לשמור את ההורדה")
        return file
    }

    // A download that failed, in Kav's own words: they're made when it's read, so they follow the language Kav shows then.
    class Said(private val en: String, private val he: String) : java.io.IOException() {
        override val message: String get() = T(en, he)
    }

    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ctx.packageManager.canRequestPackageInstalls()

    fun askInstallPermission(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun install(ctx: Context, file: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", file)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
