package app.wtm

import app.wtm.link.FrameReader
import app.wtm.link.FrameWriter
import app.wtm.link.KeyboardHid
import app.wtm.link.Pairing
import app.wtm.link.Wire
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class LinkTest {
    @Test fun `los mensajes llegan enteros y en orden`() {
        val out = ByteArrayOutputStream()
        FrameWriter(out).apply { write(Wire.HELLO, "hola"); write(Wire.START, ByteArray(70_000) { it.toByte() }); write(Wire.BYE, ByteArray(0)) }
        val r = FrameReader(ByteArrayInputStream(out.toByteArray()))
        r.next().let { assertEquals(Wire.HELLO, it.type); assertEquals("hola", it.text()) }
        r.next().let { assertEquals(70_000, it.size); assertArrayEquals(ByteArray(70_000) { i -> i.toByte() }, it.bytes()) }
        assertEquals(Wire.BYE, r.next().type)
    }

    @Test fun `un desconocido no puede pedir memoria sin limite`() {
        val huge = byteArrayOf(1, 0x7F, -1, -1)
        assertThrows(IOException::class.java) { FrameReader(ByteArrayInputStream(huge)).next(8 * 1024) }
    }

    @Test fun `el codigo coincide solo si los dos ven el mismo certificado`() {
        val a = Pairing.nonce(); val b = Pairing.nonce()
        val mine = Pairing.code("aa11", "tablet", a, b)
        assertEquals(mine, Pairing.code("AA11", "tablet", a, b))
        assertTrue(mine.matches(Regex("\\d{6}")))
        assertNotEquals(mine, Pairing.code("bb22", "tablet", a, b))
        assertNotEquals(mine, Pairing.code("aa11", "otra", a, b))
    }

    @Test fun `el compromiso delata un numero cambiado`() {
        val n = Pairing.nonce()
        assertArrayEquals(Pairing.commit(n), Pairing.commit(n.copyOf()))
        assertTrue(!Pairing.commit(n).contentEquals(Pairing.commit(Pairing.nonce())))
    }

    @Test fun `el teclado combina modificadores y suelta todo`() {
        val k = KeyboardHid()
        assertArrayEquals(byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0), k.apply(0xE0, true))
        assertArrayEquals(byteArrayOf(1, 0, 0x1D, 0, 0, 0, 0, 0), k.apply(0x1D, true))
        assertNull(k.apply(0x1D, true))
        assertArrayEquals(ByteArray(8), k.releaseAll())
        assertNull(k.releaseAll())
    }
}
