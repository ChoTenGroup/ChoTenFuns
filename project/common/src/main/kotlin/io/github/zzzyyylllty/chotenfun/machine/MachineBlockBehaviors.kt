package io.github.zzzyyylllty.chotenfun.machine

import net.momirealms.craftengine.core.block.behavior.BlockBehavior
import net.momirealms.craftengine.core.block.behavior.BlockBehaviorType
import net.momirealms.craftengine.core.block.behavior.BlockBehaviors
import net.momirealms.craftengine.core.registry.BuiltInRegistries
import net.momirealms.craftengine.core.util.Key
import taboolib.common.platform.function.warning

/**
 * `chotenfun:machine` 行为类型注册 (与 PowerBlockBehaviors 相同的纪律:
 * LOAD 阶段注册, 插件 reload 重跑时复用已注册条目)。
 */
object MachineBlockBehaviors {
    lateinit var MACHINE: BlockBehaviorType<BlockBehavior>
        private set

    @Volatile
    var registered: Boolean = false
        private set

    fun register() {
        if (::MACHINE.isInitialized) return
        val key = Key.of(MachineBlockBehavior.TYPE)
        MACHINE = try {
            BlockBehaviors.register(key, MachineBlockBehavior.FACTORY)
        } catch (t: Throwable) {
            warning("[ChoTenFuns] Machine behavior already registered in CraftEngine, reusing it")
            @Suppress("UNCHECKED_CAST")
            val existing = BuiltInRegistries.BLOCK_BEHAVIOR_TYPE.getValue(key) as? BlockBehaviorType<BlockBehavior>
            existing ?: throw IllegalStateException("Failed to register or locate ${MachineBlockBehavior.TYPE}", t)
        }
        registered = true
        taboolib.common.platform.function.info("[ChoTenFuns] Registered block behavior type: ${MachineBlockBehavior.TYPE}")
    }
}
