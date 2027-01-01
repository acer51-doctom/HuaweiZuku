package moe.shizuku.manager.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ServiceCallReplyTest {

    @Test
    fun readsAnInt() {
        val words = ServiceCallReply.words("m", "Result: Parcel(00000000 00009017   '.....')\n")
        assertEquals(0x9017, ServiceCallReply.int(words))
    }

    @Test
    fun acceptsAnEmptyReply() {
        assertEquals(0, ServiceCallReply.int(ServiceCallReply.words("m", "Result: Parcel(00000000    '....')")))
    }

    @Test
    fun throwsOnExceptionOrGarbage() {
        val exception = "Result: Parcel(\n  0x00000000: ffffffff 00000010 00650053 '........S.e.'\n)"
        assertThrows(IllegalStateException::class.java) { ServiceCallReply.words("m", exception) }
        assertThrows(IllegalStateException::class.java) { ServiceCallReply.words("m", "Result: Parcel(ffffffff 00000001 '....')") }
        assertThrows(IllegalStateException::class.java) { ServiceCallReply.words("m", "service: Service adb does not exist") }
    }
}
