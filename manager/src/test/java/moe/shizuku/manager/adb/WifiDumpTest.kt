package moe.shizuku.manager.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The dumps follow the Android 12 format, with made-up addresses. */
class WifiDumpTest {

    private fun info(ssid: String, bssid: String, state: String = "COMPLETED") =
        "mWifiInfo SSID: $ssid, BSSID: $bssid, MAC: 11:22:33:44:55:66, Security type: 2, " +
                "Supplicant state: $state, Wi-Fi standard: 5, RSSI: -50, Net ID: 3"

    @Test
    fun readsTheConnection() {
        assertEquals(
            WifiNetwork("Home", "aa:bb:cc:dd:ee:01"),
            WifiDump.currentNetwork("Wi-Fi is enabled\n  ${info("\"Home\"", "AA:BB:CC:DD:EE:01")}\r\nmore")
        )
    }

    @Test
    fun ignoresOtherNetworksInTheDump() {
        val dump = """
            last bssid=aa:bb:cc:dd:ee:02
            last bssid=aa:bb:cc:dd:ee:02
            BSSID: aa:bb:cc:dd:ee:02 SSID: "Home"
            ${info("\"Cafe\"", "aa:bb:cc:dd:ee:03")}
        """.trimIndent()
        assertEquals(WifiNetwork("Cafe", "aa:bb:cc:dd:ee:03"), WifiDump.currentNetwork(dump))
    }

    @Test
    fun aNetworkNameCannotPretendToBeABssid() {
        val dump = info("\"x, BSSID: aa:bb:cc:dd:ee:09\"", "aa:bb:cc:dd:ee:03")
        assertEquals("aa:bb:cc:dd:ee:03", WifiDump.currentNetwork(dump)?.bssid)
    }

    @Test
    fun returnsNullWithoutAConnection() {
        assertNull(WifiDump.currentNetwork(""))
        // The line says there is no connection, so what was used before doesn't matter.
        assertNull(WifiDump.currentNetwork(info("<unknown ssid>", "<none>", "DISCONNECTED") + "\nbssid=aa:bb:cc:dd:ee:02"))
        assertNull(WifiDump.currentNetwork(info("<unknown ssid>", "<none>", "DISCONNECTED")))
        assertNull(WifiDump.currentNetwork(info("\"Home\"", "02:00:00:00:00:00")))
        assertNull(WifiDump.currentNetwork(info("\"Home\"", "aa:bb:cc:dd:ee:01", "SCANNING")))
    }

    @Test
    fun fallsBackToTheMostListedBssid() {
        val dump = "bssid=aa:bb:cc:dd:ee:02\nBSSID: aa:bb:cc:dd:ee:01\nbssid=AA:BB:CC:DD:EE:01\nbssid=bc:f8:**:**:57:5a"
        val expected = WifiNetwork(null, "aa:bb:cc:dd:ee:01", guessed = true)
        assertEquals(expected, WifiDump.currentNetwork(dump))
        // Also when Huawei hides the address in the connection's own line.
        assertEquals(expected, WifiDump.currentNetwork(info("\"Home\"", "<hidden>") + "\n" + dump))
    }

    @Test
    fun fallbackResolvesAMaskedBssid() {
        val dump = "bssid=bc:f8:**:**:57:5a\nbssid=bc:f8:**:**:57:5a\nHome bc:f8:12:34:57:5a: -128"
        assertEquals(WifiNetwork(null, "bc:f8:12:34:57:5a", guessed = true), WifiDump.currentNetwork(dump))
    }

    @Test
    fun refusesToChooseBetweenTwoConnections() {
        val dump = info("\"A\"", "aa:bb:cc:dd:ee:01") + "\n" + info("\"B\"", "aa:bb:cc:dd:ee:02")
        assertNull(WifiDump.currentNetwork(dump))
    }

    @Test
    fun hidesAnUnknownName() {
        val network = WifiDump.currentNetwork(info("<unknown ssid>", "aa:bb:cc:dd:ee:01"))
        assertEquals(WifiNetwork(null, "aa:bb:cc:dd:ee:01"), network)
    }

    @Test
    fun resolvesAMaskedBssidWithOneMatch() {
        val dump = info("\"Home\"", "bc:f8:**:**:57:5a") + "\nHome bc:f8:12:34:57:5a: -128\nx bc:f8:12:34:57:5b"
        assertEquals("bc:f8:12:34:57:5a", WifiDump.currentNetwork(dump)?.bssid)
    }

    @Test
    fun breaksAMaskedTieByNetworkName() {
        val dump = info("\"Home\"", "bc:f8:**:**:57:5a") + "\nHome bc:f8:12:34:57:5a\nOther bc:f8:99:99:57:5a"
        assertEquals("bc:f8:12:34:57:5a", WifiDump.currentNetwork(dump)?.bssid)
    }

    @Test
    fun refusesToGuessAMaskedBssid() {
        val masked = info("\"Home\"", "bc:f8:**:**:57:5a")
        assertNull(WifiDump.currentNetwork(masked))
        assertNull(WifiDump.currentNetwork("$masked\nHome bc:f8:12:34:57:5a\nHome bc:f8:99:99:57:5a"))
    }
}
