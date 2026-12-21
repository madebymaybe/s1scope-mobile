package com.s1scope.mobile.data

import android.content.Context
import android.content.pm.PackageManager
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.OkioFilePrivateKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.ForwardingSource
import okio.Path.Companion.toOkioPath
import okio.source
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Installing/updating S1Scope Node on the scooter from this phone, the way
 * OpenDash Companion installs OpenDash: speak ADB (port 5555) directly with
 * Kadb, no PC and no `adb` binary. On a fresh scooter whose adbd does not yet
 * trust this phone, first authorize this phone's ADB key over the scooter's
 * diagnostics service ([WifiCanProvisioner]) — preserving every key already
 * authorized there (OpenDash's included).
 *
 * The APK comes from the static release manifest's `node` entry, is checked
 * against the manifest SHA-256 when present, and is always checked against
 * the pinned S1Scope Node release signing certificate before it is sent.
 */
object NodeInstaller {
    const val NODE_PACKAGE = "com.olaha.telemetry"
    const val NODE_ACTIVITY = "com.olaha.telemetry/com.olaha.service.MainActivity"
    const val ADB_PORT = 5555

    /** SHA-256 (hex) of the S1Scope Node release signing certificate. */
    const val NODE_RELEASE_CERT_SHA256 =
        "28304eefe28d6c890bb10a582fdfdde4faeeed2b251df1909482dca627c208aa"

    const val KEY_COMMENT = "s1scope-mobile"

    data class InstalledNode(val versionCode: Int, val versionName: String)

    sealed class StatusResult {
        /** ADB answered and the Node version was read (null = not installed). */
        data class Ok(val installed: InstalledNode?) : StatusResult()
        /** The scooter's adbd does not trust this phone's key yet. */
        data object Unauthorized : StatusResult()
        data class Unreachable(val detail: String) : StatusResult()
    }

    sealed class InstallResult {
        data class Success(val installed: InstalledNode) : InstallResult()
        data object Unauthorized : InstallResult()
        data class Failed(val message: String) : InstallResult()
    }

    fun interface Progress {
        fun onProgress(fraction: Float)
    }

    // -- ADB identity -------------------------------------------------------

    private fun keyFile(context: Context): File = File(context.filesDir, "s1scope-adbkey")

    /** This phone's ADB public-key line for [WifiCanProvisioner] / manual setup. */
    fun publicKeyLine(context: Context): String {
        KadbCert.configure(OkioFilePrivateKeyStore(keyFile(context).toOkioPath()))
        val pem = KadbCert.ensureReady().privateKeyPem
        return AdbPubkey.line(pem, KEY_COMMENT)
    }

    private fun ensureKey(context: Context) {
        KadbCert.configure(OkioFilePrivateKeyStore(keyFile(context).toOkioPath()))
        KadbCert.ensureReady()
    }

    /** True when a short-lived Kadb client can run a shell line on [host]. */
    suspend fun shellAccepted(host: String): Boolean = withContext(Dispatchers.IO) {
        shellProbe(host) == null
    }

    private fun shellProbe(host: String): String? {
        // Caller must have configured KadbCert (publicKeyLine/ensureKey).
        val probe = Kadb.create(host, ADB_PORT, connectTimeout = 3000, socketTimeout = 6000)
        return try {
            if (probe.shell("echo ok").output.trim() == "ok") null else "unexpected answer"
        } catch (e: Exception) {
            e.javaClass.simpleName
        } finally {
            runCatching { probe.close() }
        }
    }

    // -- Status -------------------------------------------------------------

    suspend fun nodeStatus(context: Context, host: String): StatusResult = withContext(Dispatchers.IO) {
        ensureKey(context)
        val kadb = try {
            Kadb.create(host, ADB_PORT, connectTimeout = 3000, socketTimeout = 15000)
        } catch (e: Exception) {
            return@withContext StatusResult.Unreachable(e.javaClass.simpleName)
        }
        try {
            val probe = try {
                kadb.shell("echo ok")
            } catch (e: Exception) {
                return@withContext StatusResult.Unauthorized
            }
            if (probe.output.trim() != "ok") return@withContext StatusResult.Unauthorized
            val dumpsys = kadb.shell("dumpsys package $NODE_PACKAGE").output
            StatusResult.Ok(parseDumpsysVersion(dumpsys))
        } catch (e: Exception) {
            StatusResult.Unreachable(e.javaClass.simpleName)
        } finally {
            runCatching { kadb.close() }
        }
    }

    /** Parse `versionCode`/`versionName` out of `dumpsys package` output. */
    internal fun parseDumpsysVersion(dumpsys: String): InstalledNode? {
        val code = Regex("""versionCode=(\d+)""").find(dumpsys)?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        val name = Regex("""versionName=(\S+)""").find(dumpsys)?.groupValues?.get(1) ?: return null
        return InstalledNode(code, name)
    }

    // -- ADB access setup ----------------------------------------------------

    /**
     * Authorize this phone's ADB key on the scooter (fresh-scooter path).
     * Keys already authorized are preserved. Returns null on success.
     */
    suspend fun setupAdbAccess(context: Context, host: String): String? = withContext(Dispatchers.IO) {
        val line = publicKeyLine(context)
        val reply = WifiCanProvisioner.provision(host, line) { shellAccepted(host) }
        when (reply.outcome) {
            WifiCanProvisioner.Outcome.OK -> null
            WifiCanProvisioner.Outcome.UNREACHABLE ->
                "Could not reach the scooter's diagnostics service at $host. Join the same Wi-Fi as the scooter and try again."
            WifiCanProvisioner.Outcome.UNIMPLEMENTED ->
                "This scooter does not support automatic ADB setup. Authorize this phone's key shown below with a computer (adb), or install S1Scope Node from a computer for now."
            WifiCanProvisioner.Outcome.FAILED ->
                "ADB setup failed (${reply.detail ?: "unknown error"}). You can authorize this phone's key manually — shown below — or install S1Scope Node from a computer."
        }
    }

    // -- Download + verify ----------------------------------------------------

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** The pinned release certificate check, over an APK file's signer. */
    fun apkCertSha256(context: Context, apk: File): String? {
        val info = context.packageManager.getPackageArchiveInfo(
            apk.absolutePath,
            PackageManager.GET_SIGNING_CERTIFICATES,
        ) ?: return null
        val cert = info.signingInfo?.apkContentsSigners?.firstOrNull() ?: return null
        return sha256Hex(cert.toByteArray())
    }

    private suspend fun download(context: Context, info: UpdateInfo, onProgress: Progress?): File =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "node-install").apply { mkdirs() }
            val out = File(dir, "s1scope-node-${info.versionName}.apk")
            if (out.exists() && out.length() > 0) {
                val want = info.sha256.trim().lowercase()
                if (want.isEmpty() || sha256Hex(out) == want) return@withContext out
                out.delete()
            }
            val connection = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = true
            }
            try {
                if (connection.responseCode != 200) {
                    throw IllegalStateException("Download failed (HTTP ${connection.responseCode}).")
                }
                val total = connection.contentLengthLong.coerceAtLeast(1L)
                var sent = 0L
                connection.inputStream.use { input ->
                    FileOutputStream(out).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            sent += n
                            onProgress?.onProgress((sent.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
            out
        }

    // -- Install --------------------------------------------------------------

    /**
     * Download (if needed), verify, install and start the manifest's Node
     * build on [host]. Authorizes this phone's ADB key first when the scooter
     * does not trust it yet. [onStage] reports coarse stages for the UI;
     * [onProgress] tracks download/install byte movement.
     */
    suspend fun install(
        context: Context,
        host: String,
        info: UpdateInfo,
        onStage: (String) -> Unit,
        onProgress: Progress?,
    ): InstallResult = withContext(Dispatchers.IO) {
        // Download + verify before touching the scooter.
        onStage("Downloading S1Scope Node ${info.versionName}…")
        val apk = try {
            download(context, info, onProgress)
        } catch (e: Exception) {
            return@withContext InstallResult.Failed("Download failed: ${e.message ?: e.javaClass.simpleName}")
        }
        onStage("Checking the download…")
        val wantSha = info.sha256.trim().lowercase()
        if (wantSha.isNotEmpty() && sha256Hex(apk) != wantSha) {
            apk.delete()
            return@withContext InstallResult.Failed(
                "The downloaded file did not match the published checksum. Nothing was installed — try again.",
            )
        }
        val certSha = apkCertSha256(context, apk)
        if (certSha == null || certSha.lowercase() != NODE_RELEASE_CERT_SHA256) {
            return@withContext InstallResult.Failed(
                "The downloaded APK is not signed with the S1Scope Node release key. Nothing was installed.",
            )
        }

        ensureKey(context)

        // Connect; authorize this phone first when adbd refuses the key.
        var kadb: Kadb? = null
        var probeFailed = shellProbe(host) != null
        if (probeFailed) {
            onStage("Setting up scooter access…")
            val setupError = setupAdbAccess(context, host)
            if (setupError != null) return@withContext InstallResult.Failed(setupError)
            probeFailed = shellProbe(host) != null
            if (probeFailed) return@withContext InstallResult.Unauthorized
        }
        onStage("Connecting to the scooter…")
        kadb = try {
            Kadb.create(host, ADB_PORT, connectTimeout = 3000, socketTimeout = 120_000)
        } catch (e: Exception) {
            return@withContext InstallResult.Unauthorized
        }
        try {
            onStage("Installing on the scooter…")
            val total = apk.length()
            val counting = object : ForwardingSource(apk.source()) {
                private var sent = 0L
                private var lastPosted = 0L
                override fun read(sink: Buffer, byteCount: Long): Long {
                    val n = super.read(sink, byteCount)
                    if (n > 0L) {
                        sent += n
                        if (total > 0 && (sent - lastPosted >= 256 * 1024 || sent >= total)) {
                            lastPosted = sent
                            onProgress?.onProgress((sent.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                    return n
                }
            }
            try {
                counting.use { kadb.install(it, total, "-r", "-g") }
            } catch (e: IllegalStateException) {
                val raw = e.message ?: ""
                return@withContext InstallResult.Failed(
                    if (raw.contains("UPDATE_INCOMPATIBLE") || raw.contains("signatures do not match")) {
                        "The Node build on the scooter uses a different signing key (a debug build?). " +
                            "Uninstall S1Scope Node on the scooter once, then install again — note this removes its local queue."
                    } else {
                        "Install failed: ${raw.lineSequence().firstOrNull() ?: "unknown error"}"
                    },
                )
            }

            // Start Node in the background, then return the dash to its launcher.
            onStage("Starting S1Scope Node on the scooter…")
            kadb.shell("am start -n $NODE_ACTIVITY")
            delay(1500)
            kadb.shell("am start -a android.intent.action.MAIN -c android.intent.category.HOME")

            val dumpsys = kadb.shell("dumpsys package $NODE_PACKAGE").output
            val installed = parseDumpsysVersion(dumpsys)
                ?: return@withContext InstallResult.Failed(
                    "Installed, but the scooter did not report S1Scope Node afterwards. Open the scooter screen to check.",
                )
            InstallResult.Success(installed)
        } catch (e: Exception) {
            InstallResult.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { kadb?.close() }
        }
    }
}
