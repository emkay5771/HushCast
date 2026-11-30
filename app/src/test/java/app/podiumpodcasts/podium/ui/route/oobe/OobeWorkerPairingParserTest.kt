package app.podiumpodcasts.podium.ui.route.oobe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OobeWorkerPairingParserTest {

    @Test
    fun `parses hushcast pairing deep link with encoded url and token`() {
        val payload = "hushcast://pair?url=https%3A%2F%2Fmy-worker.modal.run%2F&token=sec_123"
        val parsed = OobeWorkerPairingParser.parse(payload)
        assertEquals(ParsedWorkerPairing(url = "https://my-worker.modal.run", token = "sec_123"), parsed)
    }

    @Test
    fun `parses json pairing payload`() {
        val payload = """{"url": "http://192.168.1.42:8765/", "token": "abc-xyz"}"""
        val parsed = OobeWorkerPairingParser.parse(payload)
        assertEquals(ParsedWorkerPairing(url = "http://192.168.1.42:8765", token = "abc-xyz"), parsed)
    }

    @Test
    fun `parses direct http and https urls`() {
        assertEquals(
            ParsedWorkerPairing(url = "http://192.168.0.15:8765", token = ""),
            OobeWorkerPairingParser.parse("  http://192.168.0.15:8765/  ")
        )
        assertEquals(
            ParsedWorkerPairing(url = "https://worker.example.com", token = ""),
            OobeWorkerPairingParser.parse("https://worker.example.com")
        )
    }

    @Test
    fun `returns null for invalid or non-http payloads`() {
        assertNull(OobeWorkerPairingParser.parse(""))
        assertNull(OobeWorkerPairingParser.parse("   "))
        assertNull(OobeWorkerPairingParser.parse("ftp://192.168.1.10"))
        assertNull(OobeWorkerPairingParser.parse("hushcast://pair?token=only"))
        assertNull(OobeWorkerPairingParser.parse("""{"token": "missing-url"}"""))
        assertNull(OobeWorkerPairingParser.parse("not a url at all"))
    }
}
