package io.github.zzzyyylllty.chotenfun.cargo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CargoBlueprintCodecTest {
    @Test fun `recipe survives serialized roundtrip without a recipe registry`() {
        val plan = CargoCraftPlan("cake", listOf(CraftAmount("material:milk_bucket", 3), CraftAmount("material:wheat", 3)),
            listOf(CraftAmount("material:cake", 1), CraftAmount("material:bucket", 3)))
        val encoded = CargoBlueprints.serialize(plan)
        assertEquals(plan, CargoBlueprints.deserialize(encoded))
    }

    @Test fun `exact metadata snapshots larger than writeUTF limit survive encoding`() {
        val key = "stack64:" + "A".repeat(100_000)
        val plan = CargoCraftPlan("custom", listOf(CraftAmount(key, 1)), listOf(CraftAmount("material:stone", 1)),
            List(9) { key })
        val encoded = CargoBlueprints.serialize(plan)
        val read = assertNotNull(CargoBlueprints.deserialize(encoded))
        assertEquals(plan.ingredients, read.ingredients)
        assertEquals(plan.products, read.products)
        assertEquals(emptyList(), read.grid, "The decorative matrix must not duplicate huge exact snapshots")
    }

    @Test fun `invalid and truncated payloads fail closed`() {
        val encoded = CargoBlueprints.serialize(CargoCraftPlan("recipe", listOf(CraftAmount("iron", 1)), listOf(CraftAmount("result", 1))))
        assertNull(CargoBlueprints.deserialize("not base64"))
        assertNull(CargoBlueprints.deserialize(encoded.dropLast(12)))
        assertNull(CargoBlueprints.deserialize("AAAAAw=="))
    }
}
