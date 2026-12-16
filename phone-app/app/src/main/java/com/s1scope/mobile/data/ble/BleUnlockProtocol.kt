package com.s1scope.mobile.data.ble

import java.util.UUID

/**
 * Wire constants of the BLE unlock protocol (phone side).
 *
 * Mirrors `docs/BLE_UNLOCK_PROTOCOL.md` in ola-ha-companion and the scooter's
 * `BleUnlockController` constants exactly; changing any UUID or code here
 * breaks interoperability. Phase 1 on the scooter is log-only, so a
 * well-formed, authenticated request normally yields result code 5
 * ([RESULT_ACTUATOR_NOT_IMPLEMENTED]) — never a claim that the vehicle
 * actually unlocked. Newer actuating scooter builds instead return code 1
 * ([RESULT_ACCEPTED], accepted/confirmed), code 7
 * ([RESULT_VEHICLE_COMMAND_SEND_FAILED], nothing unlocked) or code 8
 * ([RESULT_DISPATCHED_UNCONFIRMED], dispatched but unconfirmed); code 5 is
 * kept unchanged for backward compatibility with log-only builds.
 */
object BleUnlockProtocol {
    /** GATT service advertised by the scooter for connection unlock. */
    val GATT_SERVICE_UUID: UUID = UUID.fromString("f3f9d4f9-59a1-43a0-ad0b-b8f68a5a5af6")

    /** READ: 32-byte single-use nonce (a fresh nonce per read, latest wins). */
    val CHALLENGE_UUID: UUID = UUID.fromString("4652ecce-b9be-4b99-9f90-8a48a70e35a1")

    /** WRITE (with response): `0x01 || proof[32]` (33 bytes). */
    val COMMAND_UUID: UUID = UUID.fromString("472f5a69-392c-4d54-a56d-8780a8093d33")

    /** READ/NOTIFY: 1-byte result code (see [BleUnlockProtocol] result codes). */
    val STATUS_UUID: UUID = UUID.fromString("67a1c98f-bedd-40c8-b2ee-b9b0785b3573")

    /**
     * Service the *phone* advertises (with 20-byte service data) for proximity.
     * 16-bit UUID 0xFEA1 in canonical Bluetooth-base form, so the UUID list
     * and the service data fit a 31-byte legacy advertising PDU.
     */
    val PROXIMITY_SERVICE_UUID: UUID = UUID.fromString("0000fea1-0000-1000-8000-00805f9b34fb")

    /** Command byte: unlock request. */
    const val COMMAND_UNLOCK: Byte = 0x01

    /** Command byte: lock request (proof in the `lock-v1` domain). */
    const val COMMAND_LOCK: Byte = 0x02

    /** Total command payload size: command byte + 32-byte proof. */
    const val COMMAND_PAYLOAD_SIZE: Int = 1 + BleUnlockAuth.PROOF_BYTES

    // Result codes (1 byte, mirrored in the status characteristic).
    const val RESULT_IDLE = 0
    const val RESULT_ACCEPTED = 1
    const val RESULT_AUTH_FAILED = 2
    const val RESULT_DENIED_BY_VEHICLE_STATE = 3
    const val RESULT_RATE_LIMITED_OR_LOCKED_OUT = 4
    const val RESULT_ACTUATOR_NOT_IMPLEMENTED = 5
    const val RESULT_MALFORMED = 6

    /** Scooter received the request but sending the vehicle command failed. */
    const val RESULT_VEHICLE_COMMAND_SEND_FAILED = 7

    /** Command dispatched, but the vehicle did not report unlocked afterwards. */
    const val RESULT_DISPATCHED_UNCONFIRMED = 8

    /** The 33-byte command payload: `command || proof`. */
    fun buildCommandPayload(command: Byte, proof: ByteArray): ByteArray {
        require(command == COMMAND_UNLOCK || command == COMMAND_LOCK) {
            "command must be COMMAND_UNLOCK or COMMAND_LOCK"
        }
        require(proof.size == BleUnlockAuth.PROOF_BYTES) {
            "proof must be ${BleUnlockAuth.PROOF_BYTES} bytes"
        }
        return byteArrayOf(command) + proof
    }

    /**
     * Whether [code] is a Done (accepted/logged) result for the client
     * progress mapping in `BleUnlockClient`. Only code 1 (accepted and
     * confirmed by the scooter) and code 5 (authenticated and logged by a
     * log-only build) are Done. Every other code — including 7 (vehicle
     * command send failed, nothing unlocked) and 8 (command dispatched but
     * unconfirmed) — is deliberately not Done: the client maps those to
     * Failed, so an unconfirmed or failed actuation is never presented as
     * an unlocked-claiming success.
     */
    fun isDoneResultCode(code: Int): Boolean =
        code == RESULT_ACCEPTED || code == RESULT_ACTUATOR_NOT_IMPLEMENTED

    /**
     * User-facing message for a scooter result code. Pure function so the
     * mapping is unit-testable and stays honest about the log-only phase:
     * code 5 means the scooter authenticated and *logged* the request —
     * actuation is not implemented yet, so the vehicle did not unlock.
     * Code 5 is kept as-is for log-only builds; actuating builds use codes
     * 1, 7 and 8 above.
     */
    fun messageForResultCode(code: Int, locking: Boolean = false): String = when (code) {
        RESULT_IDLE ->
            "No result yet (the scooter reported idle)."

        RESULT_ACCEPTED ->
            if (locking) {
                "Accepted and confirmed — the scooter locked."
            } else {
                "Accepted and confirmed — the scooter accepted the unlock request and confirmed it."
            }

        RESULT_AUTH_FAILED ->
            "Authentication failed — check that the BLE secret matches the scooter's secret."

        RESULT_DENIED_BY_VEHICLE_STATE ->
            if (locking) {
                "Denied by vehicle state — locking needs the scooter parked, stationary and " +
                    "unlocked with fresh telemetry."
            } else {
                "Denied by vehicle state — the scooter refused the request. Check that connection " +
                    "unlock is enabled on the scooter and that the vehicle is parked, locked and " +
                    "stationary with fresh telemetry."
            }

        RESULT_RATE_LIMITED_OR_LOCKED_OUT ->
            "Rate-limited or locked out — wait before trying again. Repeated authentication " +
                "failures lock the scooter out for 60 seconds."

        RESULT_ACTUATOR_NOT_IMPLEMENTED ->
            "Scooter authenticated the request and logged it, but vehicle actuation is not " +
                "implemented yet"

        RESULT_MALFORMED ->
            "Malformed request — the scooter could not parse the unlock request (protocol error)."

        RESULT_VEHICLE_COMMAND_SEND_FAILED ->
            if (locking) {
                "Scooter received your request but sending the vehicle command failed. " +
                    "Nothing was locked; check S1Scope Node's BLE status for the error."
            } else {
                "Scooter received your request but sending the vehicle command failed. " +
                    "Nothing was unlocked; check S1Scope Node's BLE status for the error."
            }

        RESULT_DISPATCHED_UNCONFIRMED ->
            if (locking) {
                "Scooter sent the lock command but the vehicle did not report locked " +
                    "afterwards. Check the scooter before assuming it is locked."
            } else {
                "Scooter sent the unlock command but the vehicle did not report unlocked " +
                    "afterwards. Check the scooter before assuming it is locked/unlocked."
            }

        else ->
            "Unexpected result from the scooter (code $code)."
    }
}
