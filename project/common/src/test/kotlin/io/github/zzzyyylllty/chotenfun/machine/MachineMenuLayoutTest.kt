package io.github.zzzyyylllty.chotenfun.machine

import io.github.zzzyyylllty.chotenfun.menu.MenuDefinition
import io.github.zzzyyylllty.chotenfun.menu.MenuLayout
import io.github.zzzyyylllty.chotenfun.menu.MenuSlot
import io.github.zzzyyylllty.chotenfun.menu.MenuSlotRole
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MachineMenuLayoutTest {
    private val global = MenuDefinition(
        id = "machine",
        rows = 6,
        layout = MenuLayout(explicit = listOf(
            MenuSlot(index = 45, role = MenuSlotRole.MACHINE_PAUSE),
            MenuSlot(index = 14, role = MenuSlotRole.MACHINE_ENERGY),
        )),
    )

    private fun definition(ui: MachineUiConfig) = MachineDefinition(id = "layout_test", name = "Test", ui = ui)

    @Test
    fun `global skin keeps machine rows and button positions without covering output`() {
        val def = definition(MachineUiConfig(rows = 3, layout = listOf("#########", "#I#X#O#WS", "#####N#KR")))
        MachineDefinitionRegistry.register(def)
        val slots = MachineDefinitionRegistry.slotMap(def)
        assertEquals(54, MachineMenuLayout.SIZE)
        assertEquals(12, MachineMenuLayout.iconSlot(def, slots, global, MenuSlotRole.MACHINE_PROGRESS, 'X'))
        assertEquals(16, MachineMenuLayout.iconSlot(def, slots, global, MenuSlotRole.MACHINE_ENERGY, 'W'))
        assertEquals(25, MachineMenuLayout.iconSlot(def, slots, global, MenuSlotRole.MACHINE_PAUSE, 'K'))
        assertEquals(SlotRole.OUTPUT, slots.slotAt(14)?.role)
        assertNull(slots.slotAt(12))
    }

    @Test
    fun `explicit skin positions are honored but cannot hide storage or reenable disabled icons`() {
        val ui = MachineFileParser.parseUi(MemoryConfigurationSection.fromMap(mapOf(
            "menu" to "custom_machine",
            "layout" to listOf("#########", "#I#X#O#WS", "#####N#KR"),
        )))
        assertEquals("custom_machine", ui.menuId)
        val def = definition(ui)
        MachineDefinitionRegistry.register(def)
        val slots = MachineDefinitionRegistry.slotMap(def)
        assertEquals(6, ui.rows)
        assertEquals(45, MachineMenuLayout.iconSlot(def, slots, global, MenuSlotRole.MACHINE_PAUSE, 'K'))
        assertNull(MachineMenuLayout.iconSlot(def, slots, global, MenuSlotRole.MACHINE_ENERGY, 'W'))
        assertNull(MachineMenuLayout.iconSlot(def, slots, global, MenuSlotRole.MACHINE_PAUSE, null))
    }

    @Test
    fun `all bundled machines have six rows and two inputs and outputs when used`() {
        val dir = File(javaClass.classLoader.getResource("machines")!!.toURI())
        for (file in dir.walkTopDown().filter { it.extension == "yml" }) {
            val root = MemoryConfigurationSection.fromFile(file)
            for (id in root.getKeys(false)) {
                val def = MachineFileParser.parseMachine(id, root.getConfigurationSection(id)!!)
                MachineDefinitionRegistry.register(def)
                val slots = MachineDefinitionRegistry.slotMap(def)
                assertEquals(6, def.ui.rows, id)
                assertTrue(slots.inputIndexes.isEmpty() || slots.inputIndexes.size == 2, id)
                assertTrue(slots.outputIndexes.isEmpty() || slots.outputIndexes.size == 2, id)
            }
        }
    }

    @Test
    fun `bundled solar generator has no storage and icons do not create storage in its 54 slot menu`() {
        val file = File(javaClass.classLoader.getResource("machines/generators/basic.yml")!!.toURI())
        val section = MemoryConfigurationSection.fromFile(file).getConfigurationSection("solar_generator")!!
        val def = MachineFileParser.parseMachine("solar_generator", section)
        MachineDefinitionRegistry.register(def)
        val slots = MachineDefinitionRegistry.slotMap(def)
        assertTrue(slots.slots.isEmpty())
        assertEquals(6, def.ui.rows)
        assertEquals(10, MachineMenuLayout.iconSlot(def, slots, global, MenuSlotRole.MACHINE_ENERGY, 'W'))
        assertEquals(12, MachineMenuLayout.iconSlot(def, slots, global, MenuSlotRole.MACHINE_STATUS, 'S'))
        assertEquals(14, MachineMenuLayout.iconSlot(def, slots, global, MenuSlotRole.MACHINE_INFO, 'N'))
        assertEquals(16, MachineMenuLayout.iconSlot(def, slots, global, MenuSlotRole.MACHINE_PAUSE, 'K'))
        assertEquals(17, MachineMenuLayout.iconSlot(def, slots, global, MenuSlotRole.MACHINE_REDSTONE, 'R'))
        assertNull(MachineMenuLayout.iconSlot(def, slots, global, MenuSlotRole.MACHINE_PROGRESS, 'X'))
    }
}
