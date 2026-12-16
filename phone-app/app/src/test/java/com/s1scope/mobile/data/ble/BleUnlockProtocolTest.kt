package com.s1scope.mobile.data.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wire constants, command payload layout and result-code messages. */
class BleUnlockProtocolTest {

    @Test
    fun `UUIDs match the protocol document`() {
        assertEquals(
            "f3f9d4f9-59a1-43a0-ad0b-b8f68a5a5af6",
            BleUnlockProtocol.GATT_SERVICE_UUID.toString(),
        )
        assertEquals(
            "4652ecce-b9be-4b99-9f90-8a48a70e35a1",
            BleUnlockProtocol.CHALLENGE_UUID.toString(),
        )
        assertEquals(
            "472f5a69-392c-4d54-a56d-8780a8093d33",
            BleUnlockProtocol.COMMAND_UUID.toString(),
        )
        assertEquals(
            "67a1c98f-bedd-40c8-b2ee-b9b0785b3573",
            BleUnlockProtocol.STATUS_UUID.toString(),
        )
        assertEquals(
            "0000fea1-0000-1000-8000-00805f9b34fb",
            BleUnlockProtocol.PROXIMITY_SERVICE_UUID.toString(),
        )
    }

    @Test
    fun `proximity service UUID is the 16-bit FEA1 canonical UUID and service data is 20 bytes`() {
        assertEquals(
            "0000fea1-0000-1000-8000-00805f9b34fb",
            BleUnlockProtocol.PROXIMITY_SERVICE_UUID.toString(),
        )
        val secret = ByteArray(32) { it.toByte() }
        assertEquals(20, BleUnlockAuth.proximityServiceData(secret, 42L).size)
    }

    @Test
    fun `command payload is the unlock byte followed by the 32-byte proof`() {
        val proof = ByteArray(32) { it.toByte() }
        val payload = BleUnlockProtocol.buildCommandPayload(
            BleUnlockProtocol.COMMAND_UNLOCK,
            proof,
        )
        assertEquals(33, payload.size)
        assertEquals(0x01.toByte(), payload[0])
        assertArrayEquals(proof, payload.copyOfRange(1, 33))
        assertThrows(IllegalArgumentException::class.java) {
            BleUnlockProtocol.buildCommandPayload(BleUnlockProtocol.COMMAND_UNLOCK, ByteArray(31))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BleUnlockProtocol.buildCommandPayload(0x7F, proof)
        }
    }

    @Test
    fun `lock command payload is the lock byte followed by the proof`() {
        val proof = ByteArray(32) { it.toByte() }
        val payload = BleUnlockProtocol.buildCommandPayload(
            BleUnlockProtocol.COMMAND_LOCK,
            proof,
        )
        assertEquals(33, payload.size)
        assertEquals(0x02.toByte(), payload[0])
        assertArrayEquals(proof, payload.copyOfRange(1, 33))
    }

    @Test
    fun `result codes map to the documented messages`() {
        assertEquals(
            "No result yet (the scooter reported idle).",
            BleUnlockProtocol.messageForResultCode(0),
        )
        assertEquals(
            "Accepted and confirmed — the scooter accepted the unlock request and confirmed it.",
            BleUnlockProtocol.messageForResultCode(1),
        )
        assertTrue(
            BleUnlockProtocol.messageForResultCode(2).contains("Authentication failed"),
        )
        assertTrue(
            BleUnlockProtocol.messageForResultCode(3).contains("Denied by vehicle state"),
        )
        assertTrue(
            BleUnlockProtocol.messageForResultCode(4).contains("locked out"),
        )
        assertTrue(
            BleUnlockProtocol.messageForResultCode(6).contains("Malformed"),
        )
    }

    @Test
    fun `code 5 says authenticated and logged but actuation is not implemented`() {
        val message = BleUnlockProtocol.messageForResultCode(5)
        assertEquals(
            "Scooter authenticated the request and logged it, but vehicle actuation is not " +
                "implemented yet",
            message,
        )
        // Log-only phase: the message must never claim the vehicle unlocked.
        assertFalse(message.contains("vehicle unlocked"))
        assertFalse(message.contains("unlocked —"))
        assertFalse(message.contains("has unlocked"))
    }

    @Test
    fun `code 7 says the vehicle command send failed and nothing was unlocked`() {
        assertEquals(7, BleUnlockProtocol.RESULT_VEHICLE_COMMAND_SEND_FAILED)
        val message = BleUnlockProtocol.messageForResultCode(7)
        assertEquals(
            "Scooter received your request but sending the vehicle command failed. " +
                "Nothing was unlocked; check S1Scope Node's BLE status for the error.",
            message,
        )
        // Must never claim the vehicle unlocked.
        assertTrue(message.contains("Nothing was unlocked"))
        assertFalse(message.contains("has unlocked"))
        assertFalse(message.contains("vehicle is unlocked"))
        assertFalse(message.contains("unlocked —"))
    }

    @Test
    fun `code 8 says dispatched but unconfirmed and claims no unlocked state`() {
        assertEquals(8, BleUnlockProtocol.RESULT_DISPATCHED_UNCONFIRMED)
        val message = BleUnlockProtocol.messageForResultCode(8)
        assertEquals(
            "Scooter sent the unlock command but the vehicle did not report unlocked " +
                "afterwards. Check the scooter before assuming it is locked/unlocked.",
            message,
        )
        // Reserved for dispatched-but-unconfirmed: explicitly unverified,
        // never an unlocked-claiming message.
        assertTrue(message.contains("did not report unlocked"))
        assertFalse(message.contains("has unlocked"))
        assertFalse(message.contains("vehicle is unlocked"))
        assertFalse(message.contains("unlocked —"))
        assertFalse(message.contains("now unlocked"))
    }

    @Test
    fun `only codes 1 and 5 are Done - codes 7 and 8 are Failed in the client mapping`() {
        // BleUnlockClient maps isDoneResultCode -> Done, everything else ->
        // Failed. Codes 7/8 must stay Failed (done-with-error), never Done.
        assertTrue(BleUnlockProtocol.isDoneResultCode(1))
        assertTrue(BleUnlockProtocol.isDoneResultCode(5))
        assertFalse(BleUnlockProtocol.isDoneResultCode(0))
        assertFalse(BleUnlockProtocol.isDoneResultCode(2))
        assertFalse(BleUnlockProtocol.isDoneResultCode(3))
        assertFalse(BleUnlockProtocol.isDoneResultCode(4))
        assertFalse(BleUnlockProtocol.isDoneResultCode(6))
        assertFalse(BleUnlockProtocol.isDoneResultCode(7))
        assertFalse(BleUnlockProtocol.isDoneResultCode(8))
        assertFalse(BleUnlockProtocol.isDoneResultCode(99))
        assertFalse(BleUnlockProtocol.isDoneResultCode(-1))
        // Same check via the named constants the scooter emits.
        assertFalse(
            BleUnlockProtocol.isDoneResultCode(
                BleUnlockProtocol.RESULT_VEHICLE_COMMAND_SEND_FAILED,
            ),
        )
        assertFalse(
            BleUnlockProtocol.isDoneResultCode(
                BleUnlockProtocol.RESULT_DISPATCHED_UNCONFIRMED,
            ),
        )
    }

    @Test
    fun `unknown codes are reported honestly with the code`() {
        assertTrue(BleUnlockProtocol.messageForResultCode(99).contains("99"))
        assertTrue(BleUnlockProtocol.messageForResultCode(255).contains("255"))
        assertTrue(BleUnlockProtocol.messageForResultCode(-1).contains("-1"))
    }

    @Test
    fun `every known code has a distinct message`() {
        val messages = (0..8).map(BleUnlockProtocol::messageForResultCode)
        assertEquals(9, messages.toSet().size)
    }
}
