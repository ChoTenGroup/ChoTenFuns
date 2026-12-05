package io.github.zzzyyylllty.chotenfun.cargo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransportMenuLayoutTest {
    @Test fun `advanced mesh direction cross and rule controls occupy unique nonfooter slots`() {
        val ids = listOf("facing", "north", "south", "east", "west", "up", "down", "search", "rate",
            "quantity-mode", "limit", "source-scope", "source-slots", "source-order", "target-scope", "target-slots", "target-order")
        val layout = TransportMenuLayout.options(ids)
        assertEquals(ids.toSet(), layout.values.toSet())
        assertEquals(ids.size, layout.size)
        assertTrue(layout.keys.all { it in 0..53 && it !in TransportMenuLayout.footerSlots && it != 4 })
        assertEquals("north", layout[12])
        assertEquals("facing", layout[21])
        assertEquals("south", layout[30])
    }

    @Test fun `inventory tab maps all eighteen backing slots once without templates or controls`() {
        val mapped = (0..53).mapNotNull { raw -> TransportMenuLayout.bufferSlot(raw, 18)?.let { raw to it } }
        assertEquals((0..17).toSet(), mapped.map { it.second }.toSet())
        assertEquals(18, mapped.size)
        assertTrue(mapped.none { it.first in TransportMenuLayout.templateSlots || it.first in TransportMenuLayout.footerSlots })
        assertEquals(0, TransportMenuLayout.bufferSlot(9, 18))
        assertEquals(9, TransportMenuLayout.bufferSlot(27, 18))
    }

    @Test fun `nine slot and direct transports expose only their actual buffer slots`() {
        assertEquals(9, (0..53).count { TransportMenuLayout.bufferSlot(it, 9) != null })
        assertTrue((0..53).all { TransportMenuLayout.bufferSlot(it, 0) == null })
        assertNull(TransportMenuLayout.bufferSlot(27, 9))
        assertNull(TransportMenuLayout.bufferSlot(-1, 18))
        assertNull(TransportMenuLayout.bufferSlot(54, 18))
    }
}
