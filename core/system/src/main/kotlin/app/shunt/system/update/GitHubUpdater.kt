package app.shunt.system.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import app.shunt.model.ErrorCode
import app.shunt.model.ShuntException
import app.shunt.model.UpdateInfo
import app.shunt.model.Updater
import app.shunt.system.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Self-update from GitHub Releases. The APK is accepted only if its package name is ours and its signing
 * certificates are exactly the installed app's; installation goes through a [PackageInstaller] session whose
 * result arrives at [UpdateInstallReceiver].
 */
internal class GitHubUpdater(
    context: Context,
    private val repository: String,
    private val isAppVisible: () -> Boolean,
    private val onInstallNeedsUser: (versionName: String, confirm: Intent) -> Unit,
) : Updater {
    private val app = context.applicationContext

    override suspend fun check(): UpdateInfo? = withContext(Dispatchers.IO) {
        val connection = open("https://api.github.com/repos/$repository/releases/latest")
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        try {
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) return@withContext null
            if (code !in 200..299) throw ShuntException(ErrorCode.HTTP_STATUS, "GitHub API HTTP $code")
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val release = JSONObject(body)
            if (release.optBoolean("draft") || release.optBoolean("prerelease")) return@withContext null
            val tag = release.getString("tag_name")
            if (!Versions.isNewer(tag, installedVersionName())) return@withContext null
            val assetsJson = release.optJSONArray("assets")
            val assets = (0 until (assetsJson?.length() ?: 0)).map { i ->
                val asset = assetsJson!!.getJSONObject(i)
                ReleaseAsset(asset.getString("name"), asset.getString("browser_download_url"), asset.optLong("size", -1))
            }
            val apk = ReleaseAssets.select(assets, Build.SUPPORTED_ABIS.toList()) ?: return@withContext null
            UpdateInfo(
                versionName = Versions.display(tag),
                notes = release.optString("body").orEmpty(),
                apkUrl = apk.url,
                sizeBytes = apk.sizeBytes,
                pageUrl = release.optString("html_url").ifBlank { "https://github.com/$repository/releases" },
            )
        } catch (e: IOException) {
            throw ShuntException(ErrorCode.NETWORK, e.message ?: "Network error", e)
        } catch (e: JSONException) {
            throw ShuntException(ErrorCode.UNKNOWN, e.message ?: "Malformed release data", e)
        } finally {
            connection.disconnect()
        }
    }

    override suspend fun downloadAndInstall(info: UpdateInfo, onProgress: (Float) -> Unit) {
        val apk = withContext(Dispatchers.IO) { download(info, onProgress) }
        withContext(Dispatchers.IO) { verify(apk) }
        install(apk, info.versionName)
    }

    private suspend fun download(info: UpdateInfo, onProgress: (Float) -> Unit): File {
        val dir = File(app.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, "shunt-${info.versionName}.apk")
        val partial = File(dir, target.name + ".part")
        val connection = open(info.apkUrl)
        connection.setRequestProperty("Accept", "application/octet-stream")
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw ShuntException(ErrorCode.HTTP_STATUS, "HTTP $code")
            val length = connection.contentLengthLong.takeIf { it > 0 } ?: info.sizeBytes
            val context = currentCoroutineContext()
            var done = 0L
            var reported = -1
            connection.inputStream.use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        context.ensureActive()
                        if (length > 0) {
                            val permille = (done * 1000 / length).toInt()
                            if (permille != reported) {
                                reported = permille
                                onProgress((done.toFloat() / length).coerceIn(0f, 1f))
                            }
                        }
                    }
                    output.fd.sync()
                }
            }
            if (length > 0 && done != length) throw ShuntException(ErrorCode.IO, app.getString(R.string.system_msg_update_incomplete))
            if (!partial.renameTo(target)) throw ShuntException(ErrorCode.IO, "Cannot store ${target.name}")
            onProgress(1f)
            return target
        } catch (e: IOException) {
            partial.delete()
            throw ShuntException(ErrorCode.NETWORK, e.message ?: "Download failed", e)
        } finally {
            connection.disconnect()
        }
    }

    private fun verify(apk: File) {
        val pm = app.packageManager
        val archive = archiveInfo(pm, apk.path) ?: run {
            apk.delete()
            throw ShuntException(ErrorCode.UNKNOWN, app.getString(R.string.system_msg_update_unreadable))
        }
        if (archive.packageName != app.packageName) {
            apk.delete()
            throw ShuntException(ErrorCode.UNKNOWN, app.getString(R.string.system_msg_update_package_mismatch))
        }
        val installed = installedInfo(pm)
        val expected = signerDigests(installed)
        val actual = signerDigests(archive)
        if (expected.isEmpty() || expected != actual) {
            apk.delete()
            throw ShuntException(ErrorCode.PERMISSION, app.getString(R.string.system_msg_update_signature_mismatch))
        }
    }

    private suspend fun install(apk: File, versionName: String) {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = withContext(Dispatchers.IO) {
            val id = installer.createSession(params)
            try {
                installer.openSession(id).use { session ->
                    session.openWrite("base.apk", 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out, BUFFER_SIZE) }
                        session.fsync(out)
                    }
                }
            } catch (e: IOException) {
                installer.abandonSession(id)
                throw ShuntException(ErrorCode.IO, e.message ?: "Cannot stage update", e)
            }
            id
        }
        val result = InstallSessions.register(sessionId, versionName)
        try {
            installer.openSession(sessionId).use { session ->
                session.commit(UpdateInstallReceiver.statusSender(app, sessionId))
            }
            result.await()
        } finally {
            InstallSessions.forget(sessionId)
            apk.delete()
        }
    }

    /** Called by [UpdateInstallReceiver] when the installer needs the user's confirmation. */
    fun requestUserAction(sessionId: Int, confirm: Intent) {
        val versionName = InstallSessions.versionOf(sessionId) ?: ""
        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val started = isAppVisible() && runCatching { app.startActivity(confirm) }.isSuccess
        if (!started) onInstallNeedsUser(versionName, confirm)
    }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = TIMEOUT_MS
        readTimeout = TIMEOUT_MS
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", "Shunt/${installedVersionName() ?: "0"} (Android)")
    }

    private fun installedVersionName(): String? = installedInfo(app.packageManager).versionName

    private fun installedInfo(pm: PackageManager): PackageInfo {
        val flags = signingFlags()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(app.packageName, flags)
        }
    }

    private fun archiveInfo(pm: PackageManager, path: String): PackageInfo? {
        val flags = signingFlags()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(path, flags)
        }
    }

    @Suppress("DEPRECATION")
    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    /** SHA-256 digests of the certificates currently signing the package (rotation history excluded). */
    private fun signerDigests(info: PackageInfo): Set<String> {
        val signatures: Array<Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signing = info.signingInfo ?: return emptySet()
            if (signing.hasMultipleSigners()) {
                signing.apkContentsSigners
            } else {
                signing.signingCertificateHistory?.lastOrNull()?.let { arrayOf(it) } ?: emptyArray()
            }
        } else {
            @Suppress("DEPRECATION")
            info.signatures ?: emptyArray()
        }
        val digest = MessageDigest.getInstance("SHA-256")
        return signatures.mapTo(HashSet()) { sig -> digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) } }
    }

    private companion object {
        const val TIMEOUT_MS = 20_000
        const val BUFFER_SIZE = 256 * 1024
    }
}

/** Pending install sessions waiting for their status broadcast. */
internal object InstallSessions {
    private class Pending(val versionName: String, val result: CompletableDeferred<Unit>)

    private val pending = ConcurrentHashMap<Int, Pending>()

    fun register(sessionId: Int, versionName: String): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { pending[sessionId] = Pending(versionName, it) }

    fun versionOf(sessionId: Int): String? = pending[sessionId]?.versionName

    fun succeed(sessionId: Int) {
        pending[sessionId]?.result?.complete(Unit)
    }

    fun fail(sessionId: Int, error: ShuntException) {
        pending[sessionId]?.result?.completeExceptionally(error)
    }

    fun forget(sessionId: Int) {
        pending.remove(sessionId)
    }
}
