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
 * actually unlocked.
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

    /** Command byte: unlock request. Anything else in byte 0 is malformed. */
    const val COMMAND_UNLOCK: Byte = 0x01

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

    /** The 33-byte command payload: `0x01 || proof`. */
    fun buildCommandPayload(proof: ByteArray): ByteArray {
        require(proof.size == BleUnlockAuth.PROOF_BYTES) {
            "proof must be ${BleUnlockAuth.PROOF_BYTES} bytes"
        }
        return byteArrayOf(COMMAND_UNLOCK) + proof
    }

    /**
     * User-facing message for a scooter result code. Pure function so the
     * mapping is unit-testable and stays honest about the log-only phase:
     * code 5 means the scooter authenticated and *logged* the request —
     * actuation is not implemented yet, so the vehicle did not unlock.
     */
    fun messageForResultCode(code: Int): String = when (code) {
        RESULT_IDLE ->
            "No unlock result yet (the scooter reported idle)."

        RESULT_ACCEPTED ->
            "Accepted — the scooter accepted the unlock request."

        RESULT_AUTH_FAILED ->
            "Authentication failed — check that the BLE secret matches the scooter's secret."

        RESULT_DENIED_BY_VEHICLE_STATE ->
            "Denied by vehicle state — the scooter refused the request. Check that connection " +
                "unlock is enabled on the scooter and that the vehicle is parked, locked and " +
                "stationary with fresh telemetry."

        RESULT_RATE_LIMITED_OR_LOCKED_OUT ->
            "Rate-limited or locked out — wait before trying again. Repeated authentication " +
                "failures lock the scooter out for 60 seconds."

        RESULT_ACTUATOR_NOT_IMPLEMENTED ->
            "Scooter authenticated the request and logged it, but vehicle actuation is not " +
                "implemented yet"

        RESULT_MALFORMED ->
            "Malformed request — the scooter could not parse the unlock request (protocol error)."

        else ->
            "Unexpected result from the scooter (code $code)."
    }
}
