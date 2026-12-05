package io.github.zzzyyylllty.chotenfun.cargo

import io.github.zzzyyylllty.chotenfun.machine.MemoryConfigurationSection
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 物流节点 yml 解析离线测试: 用 [MemoryConfigurationSection] 直接解析
 * `resources/cargo/` 下的内置定义文件, 验证 CargoFileParser 语义与默认值。
 */
class CargoFileParserTest {

    private fun parseResource(name: String): Map<String, CargoDefinition> {
        val url = javaClass.classLoader.getResource("cargo/$name")
            ?: error("cargo/$name not found in resources")
        val file = File(url.toURI())
        val root = MemoryConfigurationSection.fromFile(file)
        return CargoFileParser.parseFile(root, file.name).associateBy { it.id }
    }

    @Test
    fun coreNodesParse() {
        val defs = parseResource("core.yml")
        assertEquals(setOf("cargo_hub", "cargo_bridge", "cargo_injector", "cargo_terminal", "cargo_crafting_terminal"), defs.keys)

        val hub = defs.getValue("cargo_hub")
        assertEquals("hub", hub.cargoType)
        assertEquals(CargoNodeType.HUB, hub.nodeType)
        assertEquals(CargoCategory.HUB, hub.category)
        assertEquals(8, hub.linkDistance)
        assertFalse(hub.ticking())

        val bridge = defs.getValue("cargo_bridge")
        assertEquals(CargoNodeType.BRIDGE, bridge.nodeType)
        assertEquals(CargoCategory.LINK, bridge.category)
        assertFalse(bridge.ticking())

        val injector = defs.getValue("cargo_injector")
        assertEquals(CargoNodeType.INJECTOR, injector.nodeType)
        assertEquals(CargoCategory.LINK, injector.category)

        val terminal = defs.getValue("cargo_terminal")
        assertEquals(CargoNodeType.ACCESS, terminal.nodeType)
        assertEquals(CargoCategory.LINK, terminal.category)
    }

    @Test
    fun unitVariantsAndTicking() {
        val defs = parseResource("units.yml")
        assertEquals(8, defs.size)

        val plain = defs.getValue("cargo_unit")
        assertFalse(plain.variant.layered)
        assertFalse(plain.variant.limited)
        assertFalse(plain.variant.stacking)
        assertTrue(plain.ticking()) // 储存单元一律 tick: 靠 ticker 检测内容变化请求区块保存

        val limited = defs.getValue("cargo_unit_limited")
        assertTrue(limited.variant.limited)
        assertTrue(limited.ticking()) // 同上

        val layered = defs.getValue("cargo_unit_layered")
        assertTrue(layered.variant.layered)
        assertTrue(layered.ticking()) // 分层需要节拍

        val stacked = defs.getValue("cargo_unit_stacked")
        assertTrue(stacked.variant.stacking)
        assertTrue(stacked.ticking())
    }

    @Test
    fun transportsParams() {
        val defs = parseResource("transports.yml")
        assertEquals(
            setOf(
                "cargo_point_single", "cargo_point", "cargo_mesh", "cargo_chain",
                "cargo_coordinate", "cargo_wireless_tx", "cargo_wireless_rx",
                "cargo_advanced_point", "cargo_advanced_mesh", "cargo_advanced_chain", "cargo_advanced_coordinate",
                "cargo_point_transport", "cargo_mesh_transport"
            ),
            defs.keys,
        )
        for (def in defs.values) {
            assertEquals(CargoCategory.TRANSPORT, def.category, "${def.id} category")
            assertTrue(def.ticking(), "${def.id} should tick")
        }

        val pointSingle = defs.getValue("cargo_point_single")
        assertEquals(1, (pointSingle.params["range"] as Number).toInt())
        assertEquals(64, (pointSingle.params["rate"] as Number).toInt())

        val mesh = defs.getValue("cargo_mesh")
        assertEquals(576, (mesh.params["rate"] as Number).toInt())
        assertEquals(1, (mesh.params["energy-per-item"] as Number).toInt())

        val chain = defs.getValue("cargo_chain")
        assertEquals("block", chain.params["facing"])

        val wirelessTx = defs.getValue("cargo_wireless_tx")
        assertEquals("block", wirelessTx.params["facing"])
        assertEquals(2, (wirelessTx.params["energy-per-item"] as Number).toInt())
    }

    @Test
    fun machinesCategoryAndParams() {
        val defs = parseResource("machines.yml")
        assertEquals(
            setOf("cargo_recipe_encoder", "cargo_auto_crafter", "cargo_auto_crafter_reserve", "cargo_destroyer"),
            defs.keys,
        )
        for (def in defs.values) {
            assertEquals(CargoCategory.MACHINE, def.category, "${def.id} category")
            assertTrue(def.ticking(), "${def.id} should tick")
        }

        val encoder = defs.getValue("cargo_recipe_encoder")
        assertEquals("chotenfun:crafting_template", encoder.params["template"])

        val crafter = defs.getValue("cargo_auto_crafter")
        assertEquals(50, (crafter.params["energy-per-craft"] as Number).toInt())

        val destroyer = defs.getValue("cargo_destroyer")
        assertEquals(64, (destroyer.params["rate"] as Number).toInt())
    }

    @Test
    fun categoryOfCargoType() {
        assertEquals(CargoCategory.HUB, CargoCategory.of("hub"))
        assertEquals(CargoCategory.LINK, CargoCategory.of("bridge"))
        assertEquals(CargoCategory.LINK, CargoCategory.of("injector"))
        assertEquals(CargoCategory.LINK, CargoCategory.of("terminal"))
        assertEquals(CargoCategory.TRANSPORT, CargoCategory.of("point"))
        assertEquals(CargoCategory.TRANSPORT, CargoCategory.of("wireless_rx"))
        assertEquals(CargoCategory.STORAGE, CargoCategory.of("unit"))
        assertEquals(CargoCategory.MACHINE, CargoCategory.of("auto_crafter"))
        assertEquals(CargoCategory.MACHINE, CargoCategory.of("auto_crafter_reserve"))
    }

    @Test
    fun explicitCategoryAndInlineParams() {
        val yaml = """
            my_node:
              cargo-type: point
              category: transport
              node-type: access
              link-distance: 12
              params:
                rate: 32
              custom-top: true
        """.trimIndent()
        val root = MemoryConfigurationSection.fromMap(
            org.yaml.snakeyaml.Yaml().load(yaml) as Map<String, Any>
        )
        val defs = CargoFileParser.parseFile(root, "inline.yml").associateBy { it.id }
        val def = defs["my_node"]
        assertNotNull(def)
        assertEquals("point", def.cargoType)
        assertEquals(CargoCategory.TRANSPORT, def.category)
        assertEquals(CargoNodeType.ACCESS, def.nodeType)
        assertEquals(12, def.linkDistance)
        assertEquals(32, (def.params["rate"] as Number).toInt())
        assertEquals(true, def.params["custom-top"]) // 顶层平铺键并入 params
    }
}
