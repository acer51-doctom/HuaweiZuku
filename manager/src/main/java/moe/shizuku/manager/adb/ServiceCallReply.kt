package moe.shizuku.manager.adb

/** Parses what `service call` prints, e.g. `Result: Parcel(00000000 00009017   '.....')`. */
internal object ServiceCallReply {

    private val PARCEL = Regex("Parcel\\(\\s*([0-9a-fA-F ]+)")

    /** The reply's hex words. Throws if there is no reply or it carries an exception. */
    fun words(method: String, output: String): List<String> {
        val words = PARCEL.find(output)?.groupValues?.get(1)?.trim()?.split(Regex("\\s+"))
            ?: error("unexpected reply to $method: ${output.trim()}")
        // The first word is the exception code; 0 means none.
        check(words.first() == "00000000") { "$method failed: ${output.trim()}" }
        return words
    }

    /** The int after the exception code, or 0 if the reply is empty. */
    fun int(words: List<String>): Int = words.getOrNull(1)?.toLongOrNull(16)?.toInt() ?: 0
}
