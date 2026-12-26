package com.s1scope.mobile.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import com.s1scope.mobile.data.ble.BleUnlockAuth
import com.s1scope.mobile.data.ble.BleUnlockProtocol
import com.s1scope.mobile.log.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Progress of a connection-unlock attempt, surfaced to the UI.
 *
 * [Done] is used only when the scooter returned a result code for a
 * well-formed, authenticated request ([BleUnlockProtocol.RESULT_ACCEPTED]
 * or [BleUnlockProtocol.RESULT_ACTUATOR_NOT_IMPLEMENTED] in the log-only
 * phase); every rejection or local failure is [Failed] with a message.
 * Decision for the actuating-build codes: 7
 * ([BleUnlockProtocol.RESULT_VEHICLE_COMMAND_SEND_FAILED], nothing
 * unlocked) and 8 ([BleUnlockProtocol.RESULT_DISPATCHED_UNCONFIRMED],
 * dispatched but unconfirmed) are [Failed] — done-with-error semantics
 * consistent with the existing rejection codes — never [Done], so neither
 * is presented as an unlocked-claiming success. The classification itself
 * lives in [BleUnlockProtocol.isDoneResultCode] so it is unit-testable
 * without GATT/Android glue.
 */
sealed interface BleUnlockProgress {
    data object Idle : BleUnlockProgress
    data object Scanning : BleUnlockProgress
    data object Connecting : BleUnlockProgress
    data object Authenticating : BleUnlockProgress

    /** The scooter answered; [message] explains the result code honestly. */
    data class Done(val message: String, val resultCode: Int) : BleUnlockProgress

    /**
     * Local failure, timeout, or a scooter rejection / unconfirmed result
     * (codes 0/2/3/4/6/7/8 and unknown codes).
     */
    data class Failed(val message: String) : BleUnlockProgress
}

/**
 * Phone-side BLE connection-unlock client.
 *
 * Flow (per `docs/BLE_UNLOCK_PROTOCOL.md`): scan for the scooter's GATT
 * service -> connect (LE transport, no auto-connect) -> discover services
 * -> request MTU 64 (the 33-byte command write does not fit the default
 * 23-byte MTU) -> read the single-use challenge nonce -> write
 * `0x01 || HMAC-SHA256(secret, "unlock-v1" || nonce)` with response ->
 * read the status characteristic for the 1-byte result code.
 *
 * The write-response byte the scooter sends is not visible to an Android
 * GATT client (ATT write responses carry no value and
 * `onCharacteristicWrite` reports only the transport status), which is why
 * the result is read back from the status characteristic — its value is
 * already updated before the write response is sent.
 *
 * All Android glue is contained here: the scan always stops and the GATT
 * is always closed in a `finally`, `SecurityException`s (missing API 31+
 * `BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT`) become honest failures, and the
 * secret/proof bytes are never logged. The API is a single suspending
 * [unlock] call; the ViewModel launches it in `viewModelScope` (this code
 * suspends without blocking a thread while waiting for callbacks).
 */
class BleUnlockClient(context: Context) {

    private val appContext = context.applicationContext

    private val _state = MutableStateFlow<BleUnlockProgress>(BleUnlockProgress.Idle)

    /** Latest progress; starts at [BleUnlockProgress.Idle]. */
    val state: StateFlow<BleUnlockProgress> = _state.asStateFlow()

    @Volatile
    private var running = false

    /**
     * Runs one unlock (or, with [locking], lock) attempt and returns its
     * final progress (also emitted on [state]). Returns a
     * [BleUnlockProgress.Failed] immediately, without touching an in-flight
     * attempt, if one is already running.
     *
     * Transport-level failures (scan miss, connect/discover timeout, dropped
     * link, MTU/write trouble) are retried up to [MAX_ATTEMPTS] times with a
     * short backoff; later attempts scan unfiltered and match the GATT
     * service UUID manually because some phone stacks return nothing for
     * filtered scans. Scooter-side rejections (auth failure, interlock deny,
     * rate limit, malformed, failed/unconfirmed actuation) are final and
     * never retried — retrying a rejected proof would only feed the lockout.
     */
    suspend fun unlock(secretInput: ByteArray, locking: Boolean = false): BleUnlockProgress {
        synchronized(this) {
            if (running) {
                return BleUnlockProgress.Failed("A BLE unlock attempt is already in progress.")
            }
            running = true
        }
        // Work on a copy so the caller's array is untouched; wiped in finally.
        val secret = secretInput.copyOf()
        val action = if (locking) "lock" else "unlock"
        try {
            if (secret.size != BleUnlockAuth.SECRET_BYTES) {
                return failed("Save a valid BLE secret first (64 hex characters).")
            }

            val adapter = try {
                appContext.getSystemService(BluetoothManager::class.java)?.adapter
            } catch (error: SecurityException) {
                return failed(PERMISSION_MESSAGE)
            } ?: return failed("Bluetooth LE is not available on this phone.")

            val adapterEnabled = try {
                adapter.isEnabled
            } catch (error: SecurityException) {
                return failed(PERMISSION_MESSAGE)
            }
            if (!adapterEnabled) {
                return failed("Turn Bluetooth on, then try again.")
            }

            val scanner = try {
                adapter.bluetoothLeScanner
            } catch (error: SecurityException) {
                return failed(PERMISSION_MESSAGE)
            } ?: return failed("Bluetooth LE scanning is not available on this phone.")

            var lastFailure: BleUnlockProgress.Failed? = null
            for (attempt in 1..MAX_ATTEMPTS) {
                if (attempt > 1) {
                    _state.value = BleUnlockProgress.Scanning
                    AppLog.i(TAG, "BLE unlock: retrying (attempt $attempt of $MAX_ATTEMPTS)")
                    delay(RETRY_BACKOFF_MS * (attempt - 1))
                }
                val outcome = attemptOnce(
                    secret = secret,
                    scanner = scanner,
                    locking = locking,
                    action = action,
                    unfilteredScan = attempt > 1,
                )
                if (!outcome.retryable) return outcome.progress
                lastFailure = outcome.progress as? BleUnlockProgress.Failed
            }
            return lastFailure ?: failed("BLE unlock failed. See the app log for details.")
        } catch (error: CancellationException) {
            _state.value = BleUnlockProgress.Idle
            throw error
        } catch (error: Exception) {
            AppLog.w(TAG, "BLE unlock: unexpected failure: ${error.message}")
            return failed("BLE unlock failed unexpectedly. See the app log for details.")
        } finally {
            secret.fill(0)
            synchronized(this) { running = false }
        }
    }

    /** One scan -> connect -> authenticate pass; [retryable] marks transport blips. */
    private class AttemptOutcome(
        val progress: BleUnlockProgress,
        val retryable: Boolean,
    )

    private suspend fun attemptOnce(
        secret: ByteArray,
        scanner: BluetoothLeScanner,
        locking: Boolean,
        action: String,
        unfilteredScan: Boolean,
    ): AttemptOutcome {
        var scanCallback: ScanCallback? = null
        var gatt: BluetoothGatt? = null
        var ops: GattOps? = null
        try {
            // --- Scan for the scooter's GATT service -------------------------
            _state.value = BleUnlockProgress.Scanning
            AppLog.i(
                TAG,
                "BLE unlock: scanning for scooter (" +
                    (if (unfilteredScan) "unfiltered fallback" else "service filter") + ")",
            )
            val callbackHolder = ScanLatch()
            val matchesService: (ScanResult) -> Boolean = { result ->
                !unfilteredScan ||
                    result.scanRecord?.serviceUuids?.any {
                        it.uuid == BleUnlockProtocol.GATT_SERVICE_UUID
                    } == true
            }
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (matchesService(result)) callbackHolder.onFound(result.device)
                }

                override fun onBatchScanResults(results: MutableList<ScanResult>) {
                    results.firstOrNull(matchesService)?.let { callbackHolder.onFound(it.device) }
                }

                override fun onScanFailed(errorCode: Int) {
                    callbackHolder.onFailed(errorCode)
                }
            }
            scanCallback = callback
            try {
                val filters = if (unfilteredScan) {
                    emptyList()
                } else {
                    listOf(
                        ScanFilter.Builder()
                            .setServiceUuid(ParcelUuid(BleUnlockProtocol.GATT_SERVICE_UUID))
                            .build(),
                    )
                }
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                scanner.startScan(filters, settings, callback)
            } catch (error: SecurityException) {
                return AttemptOutcome(failed(PERMISSION_MESSAGE), retryable = false)
            } catch (error: Exception) {
                AppLog.w(TAG, "BLE unlock: scan could not start: ${error.message}")
                return AttemptOutcome(
                    failed("Bluetooth scan could not start on this phone."),
                    retryable = true,
                )
            }

            val device = withTimeoutOrNull(SCAN_TIMEOUT_MS) { callbackHolder.await() }
            if (device == null) {
                stopScanQuietly(scanner, callback)
                scanCallback = null
                return AttemptOutcome(
                    failed(
                        if (callbackHolder.errorCode != null) {
                            "Bluetooth scan failed (error ${callbackHolder.errorCode})."
                        } else {
                            "Scooter not found over BLE. Make sure Bluetooth is on, the phone is " +
                                "near the scooter, and the scooter's BLE connection-unlock toggle " +
                                "and secret are on/set (an off toggle looks exactly like this)."
                        },
                    ),
                    retryable = true,
                )
            }
            // Stop scanning as soon as we connect to the found device.
            stopScanQuietly(scanner, callback)
            scanCallback = null

            // --- Connect + discover ------------------------------------------
            _state.value = BleUnlockProgress.Connecting
            AppLog.i(TAG, "BLE unlock: connecting")
            val session = GattOps()
            ops = session
            val link = try {
                device.connectGatt(
                    appContext,
                    false,
                    session.callback,
                    BluetoothDevice.TRANSPORT_LE,
                )
            } catch (error: SecurityException) {
                return AttemptOutcome(failed(PERMISSION_MESSAGE), retryable = false)
            } catch (error: Exception) {
                AppLog.w(TAG, "BLE unlock: connectGatt failed: ${error.message}")
                return AttemptOutcome(
                    failed("Could not start the Bluetooth connection to the scooter."),
                    retryable = true,
                )
            } ?: return AttemptOutcome(
                failed("Could not start the Bluetooth connection to the scooter."),
                retryable = true,
            )
            gatt = link

            val connected = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { session.awaitConnected() }
            if (connected != true) {
                return AttemptOutcome(
                    failed(
                        when {
                            session.disconnected ->
                                "The Bluetooth connection to the scooter was lost."
                            else -> "Timed out connecting to the scooter over BLE. Move closer " +
                                "and try again."
                        },
                    ),
                    retryable = true,
                )
            }
            val discovering = try {
                link.discoverServices()
            } catch (error: SecurityException) {
                return AttemptOutcome(failed(PERMISSION_MESSAGE), retryable = false)
            }
            if (!discovering) {
                return AttemptOutcome(
                    failed("Service discovery could not start on the scooter connection."),
                    retryable = true,
                )
            }
            val discovered =
                withTimeoutOrNull(DISCOVER_TIMEOUT_MS) { session.awaitDiscovered() }
            if (discovered != true) {
                return AttemptOutcome(
                    failed(
                        if (session.disconnected) {
                            "The Bluetooth connection to the scooter was lost."
                        } else {
                            "Timed out discovering the scooter's BLE services."
                        },
                    ),
                    retryable = true,
                )
            }

            // --- MTU: the 33-byte command write needs more than the default 23.
            var negotiatedMtu = withTimeoutOrNull(MTU_TIMEOUT_MS) { session.awaitMtu(link) }
            if (negotiatedMtu == null || negotiatedMtu <= 0) {
                AppLog.w(TAG, "BLE unlock: MTU request did not complete; retrying once")
                negotiatedMtu = withTimeoutOrNull(MTU_TIMEOUT_MS) {
                    session.awaitMtu(link, reset = true)
                }
            }
            if (negotiatedMtu != null && negotiatedMtu > 0) {
                AppLog.i(TAG, "BLE unlock: negotiated MTU $negotiatedMtu")
            } else {
                // Non-fatal: try anyway and let the write/result surface any
                // problem instead of deadlocking on a missing callback.
                AppLog.w(TAG, "BLE unlock: MTU request did not complete; continuing")
            }

            // --- Challenge -> proof -> command -> status ---------------------
            _state.value = BleUnlockProgress.Authenticating
            val service = link.getService(BleUnlockProtocol.GATT_SERVICE_UUID)
                ?: return AttemptOutcome(
                    failed(
                        "The scooter's BLE unlock service was not found. Its connection-unlock " +
                            "toggle may be off.",
                    ),
                    retryable = true,
                )
            val challengeChar =
                service.getCharacteristic(BleUnlockProtocol.CHALLENGE_UUID)
                    ?: return AttemptOutcome(
                        failed("The scooter is missing its BLE challenge characteristic."),
                        retryable = true,
                    )
            val commandChar = service.getCharacteristic(BleUnlockProtocol.COMMAND_UUID)
                ?: return AttemptOutcome(
                    failed("The scooter is missing its BLE command characteristic."),
                    retryable = true,
                )
            val statusChar = service.getCharacteristic(BleUnlockProtocol.STATUS_UUID)
                ?: return AttemptOutcome(
                    failed("The scooter is missing its BLE status characteristic."),
                    retryable = true,
                )

            // Latest read wins on the scooter: read once, then write promptly.
            val nonce = withTimeoutOrNull(READ_TIMEOUT_MS) {
                session.awaitRead(link, challengeChar)
            } ?: return AttemptOutcome(failed(readFailureMessage(session)), retryable = true)
            if (nonce.size != BleUnlockAuth.NONCE_BYTES) {
                return AttemptOutcome(
                    failed(
                        "The scooter sent an unexpected challenge (expected " +
                            "${BleUnlockAuth.NONCE_BYTES} bytes, got ${nonce.size}).",
                    ),
                    retryable = true,
                )
            }

            val proof = if (locking) {
                BleUnlockAuth.lockProof(secret, nonce)
            } else {
                BleUnlockAuth.unlockProof(secret, nonce)
            }
            val payload = BleUnlockProtocol.buildCommandPayload(
                if (locking) BleUnlockProtocol.COMMAND_LOCK else BleUnlockProtocol.COMMAND_UNLOCK,
                proof,
            )
            try {
                val writeStatus = withTimeoutOrNull(WRITE_TIMEOUT_MS) {
                    session.awaitWrite(link, commandChar, payload)
                } ?: return AttemptOutcome(
                    failed(
                        if (session.disconnected) {
                            "The Bluetooth connection to the scooter was lost."
                        } else {
                            "Timed out sending the $action request to the scooter."
                        },
                    ),
                    retryable = true,
                )
                if (writeStatus != BluetoothGatt.GATT_SUCCESS) {
                    return AttemptOutcome(
                        failed(
                            "Sending the unlock request failed (Bluetooth status $writeStatus). " +
                                "The 33-byte write needs an MTU of at least 36; the scooter may " +
                                "have negotiated a smaller one.",
                        ),
                        retryable = true,
                    )
                }
            } finally {
                proof.fill(0)
                payload.fill(0)
            }

            // The status characteristic already holds the result code by the
            // time the write response arrives (the scooter updates it first).
            val statusBytes = withTimeoutOrNull(READ_TIMEOUT_MS) {
                session.awaitRead(link, statusChar)
            } ?: return AttemptOutcome(
                failed(
                    "The unlock request was sent, but the scooter did not return a readable " +
                        "result (protocol error).",
                ),
                retryable = true,
            )
            if (statusBytes.isEmpty()) {
                return AttemptOutcome(
                    failed("The scooter returned an empty unlock result (protocol error)."),
                    retryable = true,
                )
            }
            val code = statusBytes[0].toInt() and 0xff
            val message = BleUnlockProtocol.messageForResultCode(code, locking)
            AppLog.i(TAG, "BLE $action: scooter result code $code")
            return if (BleUnlockProtocol.isDoneResultCode(code)) {
                // Only codes 1 (accepted/confirmed) and 5 (log-only:
                // authenticated and logged, but NOT unlocked — the message
                // says exactly that) reach Done. Codes 7 (vehicle command
                // send failed) and 8 (dispatched but unconfirmed) fall
                // through to Failed below, like every other rejection.
                val done = BleUnlockProgress.Done(message, code)
                _state.value = done
                AttemptOutcome(done, retryable = false)
            } else {
                // The scooter answered: a rejection is final (never retry an
                // auth failure against the rate limiter/lockout).
                AttemptOutcome(failed(message), retryable = false)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLog.w(TAG, "BLE unlock: unexpected failure: ${error.message}")
            return AttemptOutcome(
                failed("BLE unlock failed unexpectedly. See the app log for details."),
                retryable = false,
            )
        } finally {
            if (scanCallback != null) stopScanQuietly(scanner, scanCallback)
            ops?.failPending()
            gatt?.let { link ->
                runCatching { link.disconnect() }
                runCatching { link.close() }
            }
        }
    }

    /** Records a terminal failure (also used for a permission denial before a run). */
    fun reportFailure(message: String) {
        val failure = BleUnlockProgress.Failed(message)
        _state.value = failure
    }

    private fun failed(message: String): BleUnlockProgress {
        val failure = BleUnlockProgress.Failed(message)
        _state.value = failure
        return failure
    }

    private fun readFailureMessage(session: GattOps): String =
        if (session.disconnected) {
            "The Bluetooth connection to the scooter was lost."
        } else {
            "Could not read the scooter's unlock challenge (timeout or protocol error)."
        }

    private fun stopScanQuietly(scanner: BluetoothLeScanner, callback: ScanCallback) {
        try {
            scanner.stopScan(callback)
        } catch (error: Exception) {
            AppLog.w(TAG, "BLE unlock: stopping the scan failed: ${error.message}")
        }
    }

    /** Latch for the first scan result (callbacks can race continuation setup). */
    private class ScanLatch {
        @Volatile var device: BluetoothDevice? = null
            private set

        @Volatile var errorCode: Int? = null
            private set

        @Volatile private var continuation: CancellableContinuation<BluetoothDevice?>? = null

        fun onFound(found: BluetoothDevice) {
            device = found
            val pending = continuation
            if (pending != null && pending.isActive) pending.resume(found)
        }

        fun onFailed(code: Int) {
            errorCode = code
            val pending = continuation
            if (pending != null && pending.isActive) pending.resume(null)
        }

        suspend fun await(): BluetoothDevice? {
            device?.let { return it }
            return suspendCancellableCoroutine { cont ->
                continuation = cont
                cont.invokeOnCancellation {
                    if (continuation == cont) continuation = null
                }
                device?.let { if (cont.isActive) cont.resume(it) }
            }
        }
    }

    /**
     * Per-connection GATT callback state: each stage's result is latched
     * (callbacks can fire before the await is registered) and delivered to
     * the one continuation waiting on that stage, because all stages run
     * strictly sequentially.
     */
    @SuppressLint("MissingPermission")
    private class GattOps {
        @Volatile var disconnected = false

        @Volatile private var connectedResult: Boolean? = null
        @Volatile private var discoveredResult: Boolean? = null
        @Volatile private var mtuResult: Int? = null
        @Volatile private var readValue: ByteArray? = null
        @Volatile private var readStatus: Int? = null
        @Volatile private var writeStatus: Int? = null

        @Volatile private var connectedCont: CancellableContinuation<Boolean>? = null
        @Volatile private var discoveredCont: CancellableContinuation<Boolean>? = null
        @Volatile private var mtuCont: CancellableContinuation<Int>? = null
        @Volatile private var readCont: CancellableContinuation<ByteArray?>? = null
        @Volatile private var writeCont: CancellableContinuation<Int>? = null

        val callback: BluetoothGattCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(
                gatt: BluetoothGatt,
                status: Int,
                newState: Int,
            ) {
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        val ok = status == BluetoothGatt.GATT_SUCCESS
                        connectedResult = ok
                        resumeIfActive(connectedCont) { it.resume(ok) }
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        disconnected = true
                        connectedResult = false
                        failPending()
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val ok = status == BluetoothGatt.GATT_SUCCESS
                discoveredResult = ok
                resumeIfActive(discoveredCont) { it.resume(ok) }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                val value = if (status == BluetoothGatt.GATT_SUCCESS) mtu else -1
                mtuResult = value
                resumeIfActive(mtuCont) { it.resume(value) }
            }

            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                // API < 33 path (and the delegation target on newer versions).
                handleRead(characteristic.value, status)
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) {
                handleRead(value, status)
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                writeStatus = status
                resumeIfActive(writeCont) { it.resume(status) }
            }
        }

        private fun handleRead(value: ByteArray?, status: Int) {
            readStatus = status
            readValue = if (status == BluetoothGatt.GATT_SUCCESS) value?.copyOf() else null
            // Resume with the value (or null on a transport error); if both
            // read overloads fire, only the first finds an active continuation.
            resumeIfActive(readCont) { it.resume(readValue) }
        }

        /** Wakes every waiting stage with its failure sentinel (disconnect/cleanup). */
        fun failPending() {
            connectedResult = connectedResult ?: false
            discoveredResult = discoveredResult ?: false
            mtuResult = mtuResult ?: -1
            writeStatus = writeStatus ?: -1
            resumeIfActive(connectedCont) { it.resume(false) }
            resumeIfActive(discoveredCont) { it.resume(false) }
            resumeIfActive(mtuCont) { it.resume(-1) }
            resumeIfActive(readCont) { it.resume(null) }
            resumeIfActive(writeCont) { it.resume(-1) }
        }

        suspend fun awaitConnected(): Boolean {
            connectedResult?.let { return it }
            return suspendCancellableCoroutine { cont ->
                connectedCont = cont
                cont.invokeOnCancellation {
                    if (connectedCont == cont) connectedCont = null
                }
                connectedResult?.let { if (cont.isActive) cont.resume(it) }
            }
        }

        suspend fun awaitDiscovered(): Boolean {
            discoveredResult?.let { return it }
            return suspendCancellableCoroutine { cont ->
                discoveredCont = cont
                cont.invokeOnCancellation {
                    if (discoveredCont == cont) discoveredCont = null
                }
                discoveredResult?.let { if (cont.isActive) cont.resume(it) }
            }
        }

        suspend fun awaitMtu(gatt: BluetoothGatt, reset: Boolean = false): Int {
            if (reset) mtuResult = null
            mtuResult?.let { return it }
            return suspendCancellableCoroutine { cont ->
                mtuCont = cont
                cont.invokeOnCancellation {
                    if (mtuCont == cont) mtuCont = null
                }
                val initiated = try {
                    gatt.requestMtu(REQUESTED_MTU)
                } catch (error: SecurityException) {
                    false
                }
                if (!initiated && cont.isActive) cont.resume(-1)
                mtuResult?.let { if (cont.isActive) cont.resume(it) }
            }
        }

        /** Reads one characteristic; null on transport error or no initiation. */
        suspend fun awaitRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ): ByteArray? {
            readValue = null
            readStatus = null
            return suspendCancellableCoroutine { cont ->
                readCont = cont
                cont.invokeOnCancellation {
                    if (readCont == cont) readCont = null
                }
                val initiated = try {
                    gatt.readCharacteristic(characteristic)
                } catch (error: SecurityException) {
                    false
                }
                if (!initiated && cont.isActive) cont.resume(null)
            }
        }

        /** Writes with response; returns the transport status (-1 if not initiated). */
        suspend fun awaitWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            payload: ByteArray,
        ): Int {
            writeStatus = null
            return suspendCancellableCoroutine { cont ->
                writeCont = cont
                cont.invokeOnCancellation {
                    if (writeCont == cont) writeCont = null
                }
                val initiated = try {
                    writeCharacteristic(gatt, characteristic, payload)
                } catch (error: SecurityException) {
                    false
                }
                if (!initiated && cont.isActive) cont.resume(-1)
            }
        }

        private fun writeCharacteristic(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            payload: ByteArray,
        ): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(
                    characteristic,
                    payload,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                ) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = payload
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(characteristic)
            }
        }

        private inline fun <T> resumeIfActive(
            cont: CancellableContinuation<T>?,
            block: (CancellableContinuation<T>) -> Unit,
        ) {
            if (cont != null && cont.isActive) block(cont)
        }
    }

    private companion object {
        const val TAG = "BleUnlock"

        /** Default MTU (23) cannot carry the 33-byte command; ask for 64. */
        const val REQUESTED_MTU = 64
        const val SCAN_TIMEOUT_MS = 15_000L
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val DISCOVER_TIMEOUT_MS = 10_000L
        const val MTU_TIMEOUT_MS = 5_000L
        const val READ_TIMEOUT_MS = 10_000L
        const val WRITE_TIMEOUT_MS = 10_000L

        /** Transport-failure retries per unlock request (scooter rejections are never retried). */
        const val MAX_ATTEMPTS = 3

        /** Backoff before attempt 2 / attempt 3 (gives a stuck BLE stack time to clear). */
        const val RETRY_BACKOFF_MS = 600L

        const val PERMISSION_MESSAGE =
            "Bluetooth permission is missing — grant the Bluetooth permission to use BLE unlock."
    }
}
