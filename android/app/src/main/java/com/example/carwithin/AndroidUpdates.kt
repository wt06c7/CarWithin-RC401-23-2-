package com.example.carwithin

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal object AndroidUpdates {
    const val REPO = "https://github.com/wt06c7/CarWithin-RC401-22"
    private const val API = "https://api.github.com/repos/wt06c7/CarWithin-RC401-22/releases"
    private const val MANIFEST = "update.json"
    private const val DAY = 24 * 60 * 60 * 1000L
    private val safeTag = Regex("(?:android-)?v[0-9]+(?:\\.[0-9]+){0,2}")
    private val safeVersion = Regex("[0-9]+(?:\\.[0-9]+){0,2}")
    private val safeApk = Regex("[a-zA-Z0-9._-]+\\.apk")
    private val digest = Regex("[a-fA-F0-9]{64}")

    data class Release(
        val tag: String, val name: String, val notes: String, val published: String,
        val apkSize: Long?, val hasManifest: Boolean,
    ) {
        val url get() = "$REPO/releases/tag/$tag"
    }

    data class Update(
        val release: Release,
        val version: String,
        val build: Int,
        val minSdk: Int,
        val notes: String,
        val download: String,
        val size: Long,
        val sha256: String,
    )

    private data class Candidate(val release: Release, val assets: JSONArray, val published: String)

    fun isDue(context: Context): Boolean {
        val prefs = context.getSharedPreferences("android_updates", Context.MODE_PRIVATE)
        val previous = prefs.getLong("last_check", 0)
        val now = System.currentTimeMillis()
        return now >= prefs.getLong("snoozed_until", 0) && (now < previous || now - previous >= DAY)
    }

    fun markChecked(context: Context) {
        context.getSharedPreferences("android_updates", Context.MODE_PRIVATE).edit()
            .putLong("last_check", System.currentTimeMillis())
            .apply()
    }

    fun isIgnored(context: Context, build: Int) =
        context.getSharedPreferences("android_updates", Context.MODE_PRIVATE).getInt("ignored_build", -1) == build

    fun ignore(context: Context, build: Int) =
        context.getSharedPreferences("android_updates", Context.MODE_PRIVATE).edit().putInt("ignored_build", build).apply()

    fun snooze(context: Context) =
        context.getSharedPreferences("android_updates", Context.MODE_PRIVATE).edit()
            .putLong("snoozed_until", System.currentTimeMillis() + DAY).apply()

    suspend fun history(): List<Release> = withContext(Dispatchers.IO) {
        val releases = candidates(includeLegacy = true).map { it.release }
        val tags = releases.map { it.tag }.toSet()
        releases.filter { it.tag.startsWith("android-") || "android-${it.tag}" !in tags }
    }

    suspend fun details(release: Release): Update = withContext(Dispatchers.IO) {
        val entry = JSONObject(read("$API/tags/${release.tag}", 1024 * 1024))
        val candidate = checkNotNull(candidate(entry)) { "此版本没有可校验的 Android 安装包" }
        check(candidate.release.tag == release.tag) { "发布标签不一致" }
        metadata(candidate)
    }

    suspend fun inspect(): Update? = withContext(Dispatchers.IO) {
        var firstFailure: Exception? = null
        val updates = candidates().mapNotNull { entry ->
            try {
                metadata(entry)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (firstFailure == null) firstFailure = error
                null
            }
        }
        updates.maxWithOrNull(compareBy<Update> { it.build }.thenBy { it.release.tag.startsWith("android-") })
            ?: firstFailure?.let { throw it }
    }

    private fun candidates(includeLegacy: Boolean = false): List<Candidate> {
        val result = mutableListOf<Candidate>()
        for (page in 1..5) {
            val values = JSONArray(read("$API?per_page=30&page=$page", 4 * 1024 * 1024))
            for (index in 0 until values.length()) {
                candidate(values.getJSONObject(index), includeLegacy)?.let(result::add)
            }
            if (values.length() < 30) break
        }
        return result.sortedByDescending { it.published }
    }

    private fun candidate(entry: JSONObject, includeLegacy: Boolean = false): Candidate? {
        val tag = entry.getString("tag_name")
        if (entry.optBoolean("draft") || entry.optBoolean("prerelease") || !safeTag.matches(tag)) return null
        val assets = entry.optJSONArray("assets") ?: return null
        val manifest = assets.asset(MANIFEST)
        val apk = assets.asset("CarWithin-Android-${tag.substringAfter('v')}.apk")
        if (manifest == null && !(includeLegacy && tag.startsWith("android-") && apk != null)) return null
        val published = entry.optString("published_at").takeUnless { it == "null" }.orEmpty()
        val title = entry.optString("name").takeUnless { it.isBlank() || it == "null" } ?: tag
        return Candidate(Release(tag, title, entry.optString("body").takeUnless { it == "null" }.orEmpty(),
            published, apk?.optLong("size")?.takeIf { it > 0 }, manifest != null),
            assets, maxOf(published, manifest?.optString("created_at").orEmpty()))
    }

    private fun metadata(candidate: Candidate): Update {
        val tag = candidate.release.tag
        val manifest = checkNotNull(candidate.assets.asset(MANIFEST))
        val manifestUrl = "$REPO/releases/download/$tag/$MANIFEST"
        check(manifest.getString("browser_download_url") == manifestUrl && manifest.getLong("size") in 1..131_072) {
            "Android 更新清单地址或大小无效"
        }
        val json = JSONObject(read(manifestUrl, 131_072))
        val version = json.getString("versionName")
        val build = json.getInt("versionCode")
        val minSdk = json.optInt("minSdk", 26)
        val apk = json.getString("apkName")
        val sha256 = json.getString("sha256")
        val declaredTag = json.optString("releaseTag")
        val matchesTag = if (tag.startsWith("android-")) tag == "android-v$version"
            else tag == "v$version" || declaredTag == tag
        check(safeVersion.matches(version) && matchesTag && (declaredTag.isEmpty() || declaredTag == tag) &&
            build > 0 && minSdk >= 26 && safeApk.matches(apk) && digest.matches(sha256)
        ) { "Android 更新清单内容无效" }
        val download = "$REPO/releases/download/$tag/$apk"
        val asset = checkNotNull(candidate.assets.asset(apk)) { "发布中缺少 APK 附件" }
        val assetDigest = asset.optString("digest")
        val size = asset.getLong("size")
        check(asset.getString("browser_download_url") == download && size > 0 && (!json.has("size") || json.getLong("size") == size) &&
            (assetDigest.isBlank() || assetDigest == "null" || assetDigest.equals("sha256:$sha256", true))
        ) { "APK 附件与更新清单不一致" }
        return Update(candidate.release, version, build, minSdk, json.optString("notes"), download, size, sha256)
    }

    private fun JSONArray.asset(name: String): JSONObject? =
        (0 until length()).map { getJSONObject(it) }.singleOrNull { it.optString("name") == name }

    private fun read(address: String, limit: Int): String {
        val connection = URL(address).openConnection() as HttpsURLConnection
        connection.connectTimeout = 7000
        connection.readTimeout = 7000
        connection.setRequestProperty("User-Agent", "CarWithin-Android/" + BuildConfig.VERSION_NAME)
        try {
            check(connection.responseCode == 200) { "GitHub 返回 HTTP " + connection.responseCode }
            val bytes = connection.inputStream.use { stream ->
                val result = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    check(result.size() + read <= limit) { "GitHub 响应超出大小限制" }
                    result.write(buffer, 0, read)
                }
                result.toByteArray()
            }
            return bytes.toString(Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }
}
