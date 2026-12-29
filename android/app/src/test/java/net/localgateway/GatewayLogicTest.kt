package net.localgateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM unit tests for pure logic (no Android framework calls). */
class GatewayLogicTest {

    @Test
    fun generatedCredentialsAreStrongAndUnique() {
        val a = CredentialStore.generateCredentials()
        val b = CredentialStore.generateCredentials()
        assertTrue(a.username.startsWith("user-"))
        assertEquals(17, a.username.length)
        assertTrue(a.password.length >= 24)
        assertFalse("password must be usable inside HTTP Basic (no colon)", a.password.contains(":"))
        assertEquals(64, a.token.length) // 32 bytes as hex
        assertTrue(a.token.all { it in '0'..'9' || it in 'a'..'f' })
        assertNotEquals(a.password, b.password)
        assertNotEquals(a.token, b.token)
    }

    @Test
    fun privateAddressDetection() {
        assertTrue(NetworkInfoProvider.isPrivateOrLocal("192.168.1.50"))
        assertTrue(NetworkInfoProvider.isPrivateOrLocal("10.0.0.8"))
        assertTrue(NetworkInfoProvider.isPrivateOrLocal("172.16.4.2"))
        assertTrue(NetworkInfoProvider.isPrivateOrLocal("172.31.255.1"))
        assertTrue(NetworkInfoProvider.isPrivateOrLocal("100.64.0.1")) // Tailscale CGNAT range
        assertTrue(NetworkInfoProvider.isPrivateOrLocal("127.0.0.1"))
        assertFalse(NetworkInfoProvider.isPrivateOrLocal("172.32.0.1")) // just outside 172.16/12
        assertFalse(NetworkInfoProvider.isPrivateOrLocal("8.8.8.8"))
        assertFalse(NetworkInfoProvider.isPrivateOrLocal("203.0.113.9"))
    }
}
