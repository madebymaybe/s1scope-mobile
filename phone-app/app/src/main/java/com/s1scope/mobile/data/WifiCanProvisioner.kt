package com.s1scope.mobile.data

import android.util.Base64
import io.grpc.Attributes
import io.grpc.EquivalentAddressGroup
import io.grpc.ManagedChannel
import io.grpc.NameResolver
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import io.grpc.okhttp.OkHttpChannelBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import wifican.WifiCanRpcGrpcKt
import wifican.Wifican.Command
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Authorizes this phone's ADB public key on a scooter over the firmware's
 * diagnostics gRPC service (root, port 50005), next to the keys already
 * there, and restarts adbd only if it still does not accept us. Adapted from
 * OpenDash Companion's WifiCanProvisioner (GPL-3.0).
 *
 * Existing keys are always preserved: appending (legacy MoveOS 3 heads) or
 * bind-mounting a merged staged file (standard heads) keeps every key
 * already authorized — OpenDash's, a PC's, anyone's.
 */
object WifiCanProvisioner {
    private const val PORT = 50005
    private const val CALL_DEADLINE_SECONDS = 10L

    private const val LEGACY_KEY_FILE = "/data/misc/adb/adbkeymoveos3_pub_prod"
    private const val ADB_KEYS_FILE = "/data/misc/adb/adb_keys"
    private const val STAGED_KEY_FILE = "/data/local/tmp/s1scope_adb_keys"

    enum class Outcome { OK, UNREACHABLE, UNIMPLEMENTED, FAILED }

    data class Reply(val outcome: Outcome, val detail: String? = null)

    /**
     * A shell script that leaves in [dest] every key now in [source] and
     * [pubKeyLine], each once. The keys already there belong to the owner's
     * other tools: a store holding only this phone's key would lock them out.
     */
    internal fun mergeKeysScript(pubKeyLine: String, source: String, dest: String): String = listOf(
        "T=$dest.new",
        // `echo` ends a last line that has no newline; `grep .` drops empty lines.
        "{ cat $source 2>/dev/null; echo; } | grep . > \$T",
        "grep -qF -- '${pubKeyLine.substringBefore(' ')}' \$T || echo '$pubKeyLine' >> \$T",
        "cat \$T > $dest",
        "rm -f \$T",
    ).joinToString("\n")

    /**
     * [pubKeyLine] is the adb key store line to inject, e.g.
     * "<base64> s1scope-mobile". [accepted] answers whether adbd takes this
     * phone as it runs now.
     *
     * Note on scootermode: set to `mfg` (keeps the diagnostics and ADB ports
     * open) and deliberately never set back here — restoring a previous mode
     * such as `cust` would close the ports for every other app, including
     * OpenDash. The mode resets at boot on builds that reset it.
     */
    suspend fun provision(host: String, pubKeyLine: String, accepted: suspend () -> Boolean): Reply =
        withContext(Dispatchers.IO) {
            val channel = try {
                channel(host)
            } catch (e: Exception) {
                return@withContext Reply(Outcome.UNREACHABLE, e.message ?: e.javaClass.simpleName)
            }
            try {
                // 1. Manufacturing mode keeps IPv4 5555/50005 open. Never set "cust".
                exec(channel, "setprop persist.ola.security.scootermode mfg")

                // 2. Pick the key route. A legacy (MoveOS 3) head keeps a
                //    dedicated key file; writing to it AND adb_keys is what
                //    that generation honours. A standard head has no such
                //    file: stage the merged keys and bind-mount them over
                //    /adb_keys. Either way the keys already in the store stay.
                val probe = exec(channel, "ls $LEGACY_KEY_FILE")
                val isLegacy = probe.contains("adbkeymoveos3_pub_prod") &&
                    !probe.contains("No such file", ignoreCase = true)

                if (isLegacy) {
                    exec(channel, "echo $pubKeyLine>$LEGACY_KEY_FILE")
                    exec(channel, mergeKeysScript(pubKeyLine, ADB_KEYS_FILE, ADB_KEYS_FILE))
                } else {
                    // /adb_keys is read through whatever is mounted on it
                    // now: the ROM's own file, another tool's, or this
                    // staged file from before. Merge from the live view so
                    // previously authorized keys (e.g. OpenDash's) survive.
                    exec(channel, mergeKeysScript(pubKeyLine, "/adb_keys", STAGED_KEY_FILE))
                    exec(
                        channel,
                        "cmp -s /adb_keys $STAGED_KEY_FILE || { umount -l /adb_keys; mount --bind $STAGED_KEY_FILE /adb_keys; }",
                    )
                }

                // 3. adbd reads the key store at each sign-in, so it may take
                //    this phone already. Restarting it drops every other adb
                //    session, so that happens only when it is needed.
                exec(channel, "setprop persist.adb.tcp.port 5555")
                exec(channel, "setprop service.adb.tcp.port 5555")
                if (accepted()) return@withContext Reply(Outcome.OK)

                // `stop adbd; start adbd` leaves adbd in USB mode on these
                // heads and never rebinds 5555, so `adb connect :5555` is
                // refused. Instead ask init to re-exec adbd via ctl.restart,
                // so it re-reads service.adb.tcp.port and listens on TCP.
                exec(channel, "setprop ctl.restart adbd")

                // Best-effort wait for adbd to come back LISTENing on 5555.
                // Port 5555 is hex 15B3; socket state 0A is LISTEN.
                for (i in 0 until 8) {
                    delay(1000)
                    val out = exec(channel, "cat /proc/net/tcp /proc/net/tcp6 | grep -c -iE :15B3.*0A")
                    if (out.trim().any { it in '1'..'9' }) break
                }

                Reply(Outcome.OK)
            } catch (e: StatusException) {
                Reply(outcomeFor(e.status), e.message)
            } catch (e: StatusRuntimeException) {
                Reply(outcomeFor(e.status), e.message)
            } catch (e: Exception) {
                Reply(Outcome.FAILED, e.message ?: e.javaClass.simpleName)
            } finally {
                runCatching { channel.shutdownNow() }
            }
        }

    private fun outcomeFor(status: Status): Outcome = when (status.code) {
        Status.Code.UNIMPLEMENTED -> Outcome.UNIMPLEMENTED
        Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED -> Outcome.UNREACHABLE
        else -> Outcome.FAILED
    }

    /**
     * Runs one shell command via ExecuteADBCommand and returns its output.
     *
     * ExecuteADBCommand is NOT a shell: it splits cmd_msg on whitespace and
     * execs the tokens directly (and already runs as root). So anything with
     * spaces, pipes or redirects is base64-wrapped and handed to `sh -c` as a
     * single token, with every space written as `${IFS}` for sh to expand.
     */
    private suspend fun exec(channel: ManagedChannel, command: String): String {
        val b64 = Base64.encodeToString(command.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val wrapped = "echo -n '$b64'|base64 -d|sh".replace(" ", "\${IFS}")
        val cmdMsg = "sh -c $wrapped"

        val stub = WifiCanRpcGrpcKt.WifiCanRpcCoroutineStub(channel)
            .withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
        val response = stub.executeADBCommand(Command.newBuilder().setCmdMsg(cmdMsg).build())
        return response.statusMsg ?: ""
    }

    /**
     * Builds a plaintext gRPC channel to [host]:50005. The host may be a
     * scoped IPv6 link-local such as `fe80::1%wlan0`; resolving it ourselves
     * and handing gRPC a fixed name resolver avoids URI parsing mangling
     * the `%zone`.
     */
    private fun channel(host: String): ManagedChannel {
        val address = InetSocketAddress(InetAddress.getByName(host), PORT)
        return OkHttpChannelBuilder.forTarget("fixed:///s1scope")
            .nameResolverFactory(FixedAddressResolverFactory(address))
            .usePlaintext()
            .executor(Dispatchers.IO.asExecutor())
            .build()
    }

    private class FixedAddressResolverFactory(
        private val address: SocketAddress,
    ) : NameResolver.Factory() {
        override fun getDefaultScheme(): String = "fixed"

        override fun newNameResolver(targetUri: URI, args: NameResolver.Args): NameResolver =
            object : NameResolver() {
                override fun getServiceAuthority(): String = "s1scope-scooter"

                override fun start(listener: Listener2) {
                    listener.onResult(
                        ResolutionResult.newBuilder()
                            .setAddresses(listOf(EquivalentAddressGroup(address)))
                            .setAttributes(Attributes.EMPTY)
                            .build(),
                    )
                }

                override fun shutdown() {}
            }
    }
}
