package io.github.zzzyyylllty.chotenfun.power

import net.momirealms.craftengine.core.block.behavior.BlockBehavior
import net.momirealms.craftengine.core.block.behavior.BlockBehaviorType
import net.momirealms.craftengine.core.block.behavior.BlockBehaviors
import net.momirealms.craftengine.core.registry.BuiltInRegistries
import net.momirealms.craftengine.core.util.Key
import taboolib.common.platform.function.warning

/** Registers behavior types only; block and item definitions remain external to ChoTenFuns. */
object PowerBlockBehaviors {
    lateinit var POWER_NODE: BlockBehaviorType<BlockBehavior>
        private set

    /**
     * Fallback for CE block definitions that omit [power_distance].
     * Must be set before CraftEngine parses block configs, i.e. at plugin load time.
     */
    @Volatile
    var defaultPowerDistance: Int = 0
        private set

    /**
     * When the power system is disabled the behavior skips the block entity so
     * nodes cost no memory or save data. Trade-off: the restart-restore scan in
     * [PowerNodeBridge.registerExistingNodes] walks CE block entities and will
     * find nothing - which is consistent, since nothing participates anyway.
     */
    @Volatile
    var powerEnabled: Boolean = true
        private set

    fun register(defaultPowerDistance: Int = 0, enabled: Boolean = true) {
        // 写入 defaultPowerDistance / powerEnabled 在 @Volatile 保护下对所有线程可见;
        // isInitialized + 注册路径必须原子化, 防止并发 reload 重复向 CE 注册同一 key。
        synchronized(this) {
            this.defaultPowerDistance = defaultPowerDistance.coerceAtLeast(0)
            this.powerEnabled = enabled
            if (!::POWER_NODE.isInitialized) {
                val key = Key.of(PowerNodeBlockBehavior.TYPE)
                // CE's registry throws on duplicate keys; a plugin reload (PlugManX & co.)
                // rebuilds our classloader and re-runs LOAD, so fall back to the existing entry.
                POWER_NODE = try {
                    BlockBehaviors.register(key, PowerNodeBlockBehavior.FACTORY)
                } catch (t: Throwable) {
                    warning("[ChoTenFuns] Power node behavior already registered in CraftEngine, reusing it")
                    @Suppress("UNCHECKED_CAST")
                    val existing = BuiltInRegistries.BLOCK_BEHAVIOR_TYPE.getValue(key) as? BlockBehaviorType<BlockBehavior>
                    existing ?: throw IllegalStateException("Failed to register or locate ${PowerNodeBlockBehavior.TYPE}", t)
                }
            }
        }
        taboolib.common.platform.function.info("[ChoTenFuns] Registered block behavior type: ${PowerNodeBlockBehavior.TYPE}")
    }
}
