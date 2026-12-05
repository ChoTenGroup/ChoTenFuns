package io.github.zzzyyylllty.chotenfun.machine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MachineSlotsTest {

    @Test
    fun `layout maps chars to slot indexes`() {
        val slots = SlotMap.fromLayout(
            rows = listOf("####I####", "#O#####W#"),
            charRoles = mapOf('I' to SlotRole.INPUT, 'O' to SlotRole.OUTPUT, 'W' to SlotRole.ENERGY),
        )
        // 行 0 列 4 -> 4; 行 1 列 1 -> 10; 行 1 列 7 -> 16
        assertEquals(4, slots.charToSlot['I'])
        assertEquals(10, slots.charToSlot['O'])
        assertEquals(16, slots.charToSlot['W'])
        assertEquals(listOf(4), slots.inputIndexes)
        assertEquals(listOf(10), slots.outputIndexes)
    }

    @Test
    fun `icon chars are indexed without becoming item slots`() {
        val slots = SlotMap.fromLayout(
            rows = listOf("#I#X#O#WS", "#####N#KR"),
            charRoles = MachineUiConfig().charRoles,
            rowOffset = 1,
        )
        assertEquals(12, slots.charToSlot['X'])
        assertEquals(16, slots.charToSlot['W'])
        assertEquals(23, slots.charToSlot['N'])
        assertEquals(25, slots.charToSlot['K'])
        assertEquals(26, slots.charToSlot['R'])
        assertEquals(listOf(10), slots.inputIndexes)
        assertEquals(listOf(14), slots.outputIndexes)
        assertNull(slots.slotAt(12))
        assertNull(slots.slotAt(25))
    }

    @Test
    fun `same char on multiple rows creates multiple slots`() {
        val slots = SlotMap.fromLayout(
            rows = listOf("IIIIIIIII", "#I#######"),
            charRoles = mapOf('I' to SlotRole.INPUT),
        )
        assertEquals(10, slots.inputIndexes.size)
    }

    @Test
    fun `display and locked slots reject interaction`() {
        val display = MachineSlot(0, SlotRole.DISPLAY)
        val locked = MachineSlot(1, SlotRole.LOCKED)
        val input = MachineSlot(2, SlotRole.INPUT)
        assertFalse(display.mayInsert())
        assertFalse(display.mayExtract())
        assertFalse(locked.mayInsert())
        assertFalse(locked.mayExtract())
        assertTrue(input.mayInsert())
        assertTrue(input.mayExtract())
    }

    @Test
    fun `filter normalizes minecraft prefix`() {
        val slot = MachineSlot(0, SlotRole.INPUT, filter = listOf("material:iron_ore"))
        assertTrue(slot.accepts("material:iron_ore"))
        assertTrue(slot.accepts("MINECRAFT:IRON_ORE"))
        assertTrue(slot.accepts(null))
        assertFalse(slot.accepts("material:gold_ore"))
        // 未过滤的槽放行一切
        assertTrue(MachineSlot(1, SlotRole.INPUT).accepts("chotenfuns:ruby"))
    }

    @Test
    fun `slot roles parse by key and name`() {
        assertEquals(SlotRole.BYPRODUCT, SlotRole.parse("byproduct"))
        assertEquals(SlotRole.ENERGY, SlotRole.parse("ENERGY"))
        assertNull(SlotRole.parse("nope"))
    }
}
