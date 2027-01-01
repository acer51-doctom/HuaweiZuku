package moe.shizuku.manager.adb

/**
 * A Wi-Fi access point: [ssid] is null if the dump doesn't show it. [guessed] means the
 * dump did not name the connection itself, so [bssid] still has to be proven right.
 */
data class WifiNetwork(val ssid: String?, val bssid: String, val guessed: Boolean = false)

/**
 * Reads the connected access point out of `dumpsys wifi`.
 *
 * The result decides which network gets trusted for wireless debugging, and Android
 * stores a BSSID as trusted without checking that it is the current one. So this looks
 * at the connection itself (the "mWifiInfo" line): the rest of the dump is full of
 * neighbouring and previously used networks.
 *
 * Huawei changes what the dump shows. Only if that line is missing or unreadable, this
 * falls back to the BSSID that is listed most often, which found the right one on a
 * P60 Pro with HarmonyOS 4.2, and marks the result as guessed.
 */
internal object WifiDump {

    private const val OCTET = "[0-9a-fA-F]{2}"
    private val FULL_ADDRESS = Regex("(?<![0-9a-fA-F:])($OCTET(?::$OCTET){5})(?!:?[0-9a-fA-F])")

    // mWifiInfo SSID: "Home", BSSID: aa:bb:cc:dd:ee:ff, MAC: ..., Supplicant state: COMPLETED, ...
    // The SSID is matched greedily: a network can put `", BSSID: ...` in its own name.
    private val CONNECTION = Regex(
        "^\\s*mWifiInfo:? SSID: (.*), BSSID: ([0-9a-fA-F*]{2}(?::[0-9a-fA-F*]{2}){5})(?=,|\\s|$)(.*)$",
        RegexOption.MULTILINE
    )
    private val LABELLED = Regex("(?i)bssid[=: ]+([0-9a-f*]{2}(?::[0-9a-f*]{2}){5})(?![0-9a-f*:])")
    private val SUPPLICANT_STATE = Regex("Supplicant state: (\\w+)")
    private val PLACEHOLDERS = setOf("00:00:00:00:00:00", "02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff")

    fun currentNetwork(dump: String): WifiNetwork? {
        val states = dump.lineSequence().filter { "mWifiInfo" in it }
            .mapNotNull { SUPPLICANT_STATE.find(it)?.groupValues?.get(1) }.toList()
        if (states.isNotEmpty() && "COMPLETED" !in states) return null

        val connections = CONNECTION.findAll(dump).mapNotNull { match ->
            val (ssid, bssid, rest) = match.destructured
            val state = SUPPLICANT_STATE.find(rest)?.groupValues?.get(1)
            if (state != null && state != "COMPLETED") return@mapNotNull null
            WifiNetwork(cleanSsid(ssid), bssid.lowercase())
        }.filter { it.bssid !in PLACEHOLDERS }.distinct().toList()

        if (connections.isEmpty()) return mostListed(dump)
        val connection = connections.singleOrNull() ?: return null
        if ('*' !in connection.bssid) return connection
        return unmask(dump, connection)?.let { connection.copy(bssid = it) }
    }

    private fun mostListed(dump: String): WifiNetwork? {
        val listed = LABELLED.findAll(dump).map { it.groupValues[1].lowercase() }
            .filter { it !in PLACEHOLDERS }
            .groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }.map { it.key }
        // Full addresses first; after a reboot every one of these lines can be masked.
        val bssid = listed.firstOrNull { '*' !in it }
            ?: listed.firstOrNull()?.let { unmask(dump, WifiNetwork(null, it)) }
        return bssid?.let { WifiNetwork(null, it, guessed = true) }
    }

    /**
     * Huawei masks the connection's BSSID (bc:f8:**:**:57:5a), at least early after boot,
     * but full addresses still appear elsewhere in the dump, e.g. next to the SSID in
     * signal lists. Accepted only if exactly one address fits; lines naming the network
     * break a tie.
     */
    private fun unmask(dump: String, connection: WifiNetwork): String? {
        fun matches(text: String) = FULL_ADDRESS.findAll(text)
            .map { it.groupValues[1].lowercase() }
            .filter { it !in PLACEHOLDERS && matchesMask(it, connection.bssid) }
            .toSet()

        val everywhere = matches(dump)
        if (everywhere.size <= 1 || connection.ssid == null) return everywhere.singleOrNull()
        return dump.lineSequence().filter { connection.ssid in it }
            .flatMap { matches(it) }.toSet().singleOrNull()
    }

    private fun matchesMask(address: String, mask: String): Boolean =
        address.indices.all { mask[it] == '*' || mask[it] == address[it] }

    private fun cleanSsid(raw: String): String? =
        raw.trim().removeSurrounding("\"").takeIf { it.isNotBlank() && it != "<unknown ssid>" }
}
