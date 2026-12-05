package io.github.zzzyyylllty.chotenfun.cargo

import net.momirealms.craftengine.core.block.BlockDefinition
import net.momirealms.craftengine.core.plugin.config.ConfigSection
import net.momirealms.craftengine.libraries.nbt.CompoundTag
import net.momirealms.craftengine.libraries.nbt.ListTag
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// ------------------------------------------------------------------ //
// 无线收发器对: 同频道 (UUID) 配对, 模板匹配传输

/**
 * 物流无线发射器: 从朝向反向相邻容器取模板匹配物品, 发送到同频道接收器位置。
 * 频道/模板按方块位置存 NBT; 区块卸载自动注销频道。
 */
class WirelessTransmitterBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    section: ConfigSection?,
) : CargoInteractiveBehavior(block, nodeType, linkDistance) {

    private val rate = section?.getInt("rate", 64)?.coerceAtLeast(1) ?: 64
    private val energyPerItem = section?.getLong("energy-per-item", 2L) ?: 2L
    /** 输入侧朝向 (默认北)。 */
    private val facing: String = section?.getString("facing", "north")?.takeIf { it.isNotBlank() } ?: "north"

    /** 每方块位置 -> 频道 (UUID 字符串)。 */
    private val channels = ConcurrentHashMap<CargoNodeKey, String>()

    /** 每方块位置 -> 模板 key 列表 (空 = 放行全部)。 */
    private val templates = ConcurrentHashMap<CargoNodeKey, MutableList<String>>()

    override fun onCargoTick(key: CargoNodeKey) {
        val channel = channels[key] ?: return
        val receiver = WirelessChannels.receiver(channel) ?: return
        val source = VanillaContainerStorage.at(CargoRouting.offset(key, CargoRouting.dirOf(facing), -1)) ?: return
        // 投递到接收器**相邻**的原版容器 (接收器自身是 CE 方块, 不是 InventoryHolder)
        val dest = WirelessChannels.receiverContainer(receiver) ?: return
        // 接收器紧挨着发射器的来源容器时, 不做自环搬运 (白扣电)
        if (ContainerSlots.sameContainer(source.backingInventory(), dest.backingInventory())) return
        val templates = templates[key].orEmpty()
        if (templates.isEmpty()) {
            CargoTransfer.move(source, dest, null, rate, energyPerItem, key)
            return
        }
        for (t in templates) {
            if (CargoTransfer.move(source, dest, t, rate, energyPerItem, key) > 0) return
        }
    }

    /** 命令/菜单设置模板列表。 */
    fun setTemplates(key: CargoNodeKey, list: List<String>) {
        templates[key] = list.toMutableList()
    }

    fun templatesOf(key: CargoNodeKey): List<String> = templates[key].orEmpty()

    fun channelOf(key: CargoNodeKey): String? = channels[key]

    /** 配置器粘贴: 把发射器频道对齐到接收器频道 (配对)。 */
    fun setChannel(key: CargoNodeKey, channel: String) {
        channels[key] = channel
    }

    override fun onNodeLoaded(key: CargoNodeKey) {
        // 频道只用于寻址接收器; 发射器本地保存 channel 即可 (无需全局登记)。
        // 已有存档频道 (loadExtra 先跑) 时**不能**覆盖成新 UUID, 否则采集好的
        // 频道配对会随区块重载丢失。
        channels.computeIfAbsent(key) { UUID.randomUUID().toString() }
    }

    override fun onNodeUnloaded(key: CargoNodeKey) {
        channels.remove(key)
        templates.remove(key)
    }

    override fun saveExtra(root: CompoundTag, key: CargoNodeKey) {
        channels[key]?.let { root.putString("channel", it) }
        templates[key]?.takeIf { it.isNotEmpty() }?.let { list ->
            val tagList = ListTag()
            for (t in list) {
                val tag = CompoundTag()
                tag.putString("key", t)
                tagList.addTag(tagList.size, tag)
            }
            root.put("templates", tagList)
        }
    }

    override fun loadExtra(root: CompoundTag, key: CargoNodeKey) {
        root.getString("channel", "").takeIf { it.isNotBlank() }?.let { channels[key] = it }
        val list = mutableListOf<String>()
        root.getList("templates")?.let { tagList ->
            for (i in 0 until tagList.size) {
                (tagList.get(i) as? CompoundTag)?.getString("key", "")?.takeIf { it.isNotBlank() }?.let { list.add(it) }
            }
        }
        if (list.isNotEmpty()) templates[key] = list
    }
}

/**
 * 物流无线接收器: 登记自己的容器位置到频道表; 发射器跨物流网投递。
 */
class WirelessReceiverBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    section: ConfigSection?,
) : CargoInteractiveBehavior(block, nodeType, linkDistance) {

    private val channels = ConcurrentHashMap<CargoNodeKey, String>()

    override fun onCargoTick(key: CargoNodeKey) {}

    override fun onNodeLoaded(key: CargoNodeKey) {
        // computeIfAbsent: loadExtra 若已恢复存档频道则复用, 否则生成临时占位 UUID。
        // 两种情况都立即登记; loadExtra 在发现占位与存档不同时会先注销占位再注册存档频道。
        val ch = channels.computeIfAbsent(key) { UUID.randomUUID().toString() }
        WirelessChannels.register(ch, key)
    }

    override fun onNodeUnloaded(key: CargoNodeKey) {
        channels.remove(key)?.let { WirelessChannels.unregister(it, key) }
    }

    fun channelOf(key: CargoNodeKey): String? = channels[key]

    override fun saveExtra(root: CompoundTag, key: CargoNodeKey) {
        channels[key]?.let { root.putString("channel", it) }
    }

    override fun loadExtra(root: CompoundTag, key: CargoNodeKey) {
        val saved = root.getString("channel", "").takeIf { it.isNotBlank() } ?: return
        // 存档里的频道必须覆盖 onNodeLoaded 随机生成的临时占位频道。
        // 若 onNodeLoaded 已先于 loadExtra 注册了临时 UUID, 必须先注销该占位,
        // 否则频道表里残留的临时条目永不清理 -> 每次区块重载泄漏一条注册。
        val placeholder = channels.put(key, saved)
        if (placeholder != null && placeholder != saved) {
            WirelessChannels.unregister(placeholder, key)
        }
        WirelessChannels.register(saved, key)
    }
}

/** 无线频道注册表 (内存; 区块卸载自动注销, 重载后由 NBT 恢复)。 */
object WirelessChannels {
    private val receivers = ConcurrentHashMap<String, CargoNodeKey>()

    fun register(channel: String, key: CargoNodeKey) {
        receivers[channel] = key
    }

    fun unregister(channel: String, key: CargoNodeKey) {
        if (receivers[channel] == key) receivers.remove(channel)
    }

    fun receiver(channel: String): CargoNodeKey? = receivers[channel]

    /** 接收器六向相邻的第一个原版容器 (投递目标)。 */
    fun receiverContainer(receiver: CargoNodeKey): VanillaContainerStorage? {
        for (dir in CargoInjectorBehavior.FACES) {
            VanillaContainerStorage.at(CargoNodeKey(receiver.worldId, receiver.x + dir[0], receiver.y + dir[1], receiver.z + dir[2]))
                ?.let { return it }
        }
        return null
    }

    val receiverCount: Int get() = receivers.size
}

// ------------------------------------------------------------------ //
// 自动合成: 蓝图 / 配方生成器 / 自动合成机

/**
 * 蓝图数据: 编码后的合成配方 (蓝图 UUID -> 机器配方 ID)。
 * 由配方生成器写入; 自动合成机读取。内存注册表 (蓝图物品 NBT 持久化后置)。
 */
object BlueprintRegistry {
    // 容量上限: 蓝图 UUID 只增不删, 无界增长会缓慢吃内存; 超限淘汰最旧条目
    private const val MAX_BLUEPRINTS = 10_000
    private val blueprints = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > MAX_BLUEPRINTS
    }

    @Synchronized
    fun put(uuid: String, recipeId: String) { blueprints[uuid] = recipeId }
    @Synchronized
    fun recipeId(uuid: String): String? = blueprints[uuid]
    @Synchronized
    fun remove(uuid: String) { blueprints.remove(uuid) }
    val size: Int get() = blueprints.size
}

/** 物流配方生成器: 蓝图编码入口 (GUI 后置; 首版命令/注册表直写)。 */
class RecipeEncoderBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    section: ConfigSection?,
) : CargoBlockBehavior(block, nodeType, linkDistance) {
    override fun onCargoTick(key: CargoNodeKey) {}
}

/**
 * 物流自动合成机: 放入已编码蓝图, 每 ChoTen tick 从物流网络凑材料合成, 产出入网。
 *
 *  - 材料: 本物流网络全部端点凑齐 (失败全量退还, 优先还原来源端点);
 *  - 产物: 主产出入网 (放不下退还材料, 保材料安全); 副产物尽力而为;
 *  - [reserve] 变体: 网络里已有产物 >= 一组时跳过合成 (只读统计, 省材料);
 *  - 计费: energy-per-craft B/次 (先查池量, 不够不抽; 电力不足停摆)。
 */
class AutoCrafterBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    section: ConfigSection?,
    private val reserve: Boolean,
) : CargoBlockBehavior(block, nodeType, linkDistance) {

    private val energyPerCraft = section?.getLong("energy-per-craft", 50L) ?: 50L

    /** 每方块位置 -> 蓝图配方 id (NBT 持久化)。 */
    private val blueprints = ConcurrentHashMap<CargoNodeKey, String>()

    override fun onCargoTick(key: CargoNodeKey) {
        val recipeId = blueprints[key]?.takeIf { it.isNotBlank() } ?: return
        val recipe = io.github.zzzyyylllty.chotenfun.machine.MachineRecipeManager.byId(recipeId) ?: return
        val network = CargoNetworkManager.network(key) ?: return
        if (!network.isUsable) return
        val endpoints = network.storages()
        if (endpoints.isEmpty()) return
        // 预留变体: 网络内已有产物 >= 一组 (maxStack) 则停 (只读统计, 无探取)
        if (reserve) {
            val maxStack = CargoTransfer.buildItem(recipe.output, 1)?.maxStackSize ?: 64
            val inNetwork = endpoints.sumOf { it.countOf(recipe.output) }
            if (inNetwork >= maxStack) return
        }
        // 抽材料 (逐配方项; 从网络端点凑齐)
        val gathered = ArrayList<Pair<CargoStorage, Pair<String, Int>>>(recipe.inputs.size)
        for (item in recipe.inputs) {
            var remaining = item.amount
            for (source in endpoints) {
                if (remaining <= 0) break
                // 单次 extract 至多抽一堆; 循环抽直至凑齐或端点掏空
                while (remaining > 0) {
                    val got = source.extract(item.normalized, remaining) ?: break
                    if (got.second <= 0) break
                    gathered.add(source to got)
                    remaining -= got.second
                }
            }
            if (remaining > 0) {
                refundAll(key, gathered, endpoints)
                return
            }
        }
        // 计费 (先查池量再抽, 避免部分扣电; 不足 -> 退还材料)
        if (energyPerCraft > 0) {
            val identity = cargoPowerIdentity(key)
            if (identity == null || io.github.zzzyyylllty.chotenfun.ChoTenFun.powerGridEnergy.stored(identity) < energyPerCraft) {
                refundAll(key, gathered, endpoints)
                return
            }
            CargoTransfer.drawEnergy(key, energyPerCraft)
        }
        // 产出入网 (放不下 -> 尝试回滚; 有产物流向下游则保留材料消耗以防复制)
        var outRemaining = recipe.outputAmount
        for (target in endpoints) {
            if (outRemaining <= 0) break
            outRemaining -= target.insert(recipe.output, outRemaining)
        }
        if (outRemaining > 0) {
            // 先撤回已放入的产物; withdraw 返回**未能撤回**的数量。
            // 若未撤回量 > 0, 说明有产物已被下游搬走 —— 此时不能退还材料:
            // 退材料 + 产物留在下游 = 每次合成白送一批产物 (复制)。
            // 若全部撤回 (unrecovered == 0), 合成彻底作废, 安全退还材料。
            val produced = recipe.outputAmount - outRemaining
            val unrecovered = if (produced > 0) withdraw(endpoints, recipe.output, produced) else 0
            if (unrecovered == 0) {
                refundAll(key, gathered, endpoints)
            }
            return
        }
        // 副产物尽力而为 (放不下不回滚主产物)
        recipe.byproduct?.let { by ->
            var byRemaining = recipe.byproductAmount
            for (target in endpoints) {
                if (byRemaining <= 0) break
                byRemaining -= target.insert(by, byRemaining)
            }
        }
    }

    /** 全量退还: 先还原来源端点, 拒收部分散到其余端点 (分层单元防丢)。 */
    private fun refundAll(
        key: CargoNodeKey,
        gathered: List<Pair<CargoStorage, Pair<String, Int>>>,
        endpoints: List<CargoStorage>,
    ) {
        for ((source, got) in gathered) {
            var remaining = got.second
            // refundInsert: 分层单元的材料取自输出区, 普通 insert 只写输入区会放不下
            remaining -= source.refundInsert(got.first, remaining)
            if (remaining <= 0) continue
            for (fallback in endpoints) {
                if (remaining <= 0) break
                if (fallback === source) continue
                remaining -= fallback.insert(got.first, remaining)
            }
            // 仍放不下: 掉落在合成机位置 (满网络极端路径; 绝不销毁)
            if (remaining > 0) {
                val world = runCatching { org.bukkit.Bukkit.getWorld(UUID.fromString(key.worldId)) }.getOrNull()
                val stack = CargoTransfer.buildItem(got.first, remaining)
                if (world != null && stack != null) {
                    world.dropItemNaturally(org.bukkit.Location(world, key.x + 0.5, key.y + 1.0, key.z + 0.5), stack)
                }
                taboolib.common.platform.function.warning("[ChoTenFuns] Auto-crafter refund: network full, dropped $remaining x ${got.first} at crafter")
            }
        }
    }

    /**
     * 回滚: 把本轮已放入网络的产物重新取回 (回滚失败时留警告)。
     *
     * 与 [refundAll] 配对使用; 返回**未能撤回**的数量 (0 = 完全撤回)。
     * 取不回说明产物已被下游搬走, 此时调用方不应退还材料。
     */
    private fun withdraw(endpoints: List<CargoStorage>, key: String, amount: Int): Int {
        var remaining = amount
        for (endpoint in endpoints) {
            if (remaining <= 0) break
            while (remaining > 0) {
                val got = endpoint.extract(key, remaining) ?: break
                if (got.second <= 0) break
                remaining -= got.second
            }
        }
        if (remaining > 0) {
            taboolib.common.platform.function.warning(
                "[ChoTenFuns] Auto-crafter rollback could not withdraw $remaining x $key " +
                    "(partial output left in network after failed craft)"
            )
        }
        return remaining
    }

    /** 来源物流网络的中枢 -> 电力网络 identity (无中枢/未接电网 = null)。 */
    private fun cargoPowerIdentity(key: CargoNodeKey): String? {
        val manager = io.github.zzzyyylllty.chotenfun.power.PowerNodeBridge.manager ?: return null
        val cargoNet = CargoNetworkManager.network(key) ?: return null
        if (!cargoNet.isUsable) return null
        val hub = cargoNet.nodes().firstOrNull { it.type == CargoNodeType.HUB } ?: return null
        val powerNet = manager.network(io.github.zzzyyylllty.chotenfun.power.PowerNodeKey(hub.key.worldId, hub.key.x, hub.key.y, hub.key.z)) ?: return null
        if (!powerNet.isUsable) return null
        return powerNet.identity
    }

    /** 设置蓝图配方 (命令/菜单)。 */
    fun setRecipe(key: CargoNodeKey, recipeId: String) {
        blueprints[key] = recipeId
    }

    fun recipeOf(key: CargoNodeKey): String? = blueprints[key]

    /** 清除蓝图 (停用该合成机)。 */
    fun clearRecipe(key: CargoNodeKey) {
        blueprints.remove(key)
    }

    override fun onNodeUnloaded(key: CargoNodeKey) {
        blueprints.remove(key)
    }

    override fun saveExtra(root: CompoundTag, key: CargoNodeKey) {
        blueprints[key]?.takeIf { it.isNotBlank() }?.let { root.putString("recipe", it) }
    }

    override fun loadExtra(root: CompoundTag, key: CargoNodeKey) {
        root.getString("recipe", "").takeIf { it.isNotBlank() }?.let { blueprints[key] = it }
    }
}

// ------------------------------------------------------------------ //
// 物流清除器 (配置器/绘制器为物品工具, 后置物品系统对接)

/**
 * 物流清除器: 每 ChoTen tick 从物流网络销毁一整批模板匹配物品。
 * 模板空 = 不工作 (防误清全网络)。
 */
class CargoDestroyerBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    section: ConfigSection?,
) : CargoBlockBehavior(block, nodeType, linkDistance) {

    private val template: String? = section?.getString("template", "")?.takeIf { it.isNotBlank() }
    private val rate = section?.getInt("rate", 64)?.coerceAtLeast(1) ?: 64

    override fun onCargoTick(key: CargoNodeKey) {
        val template = template ?: return
        val network = CargoNetworkManager.network(key) ?: return
        if (!network.isUsable) return
        // 一批次共享预算: `rate` 是**每台销毁器每 tick 的销毁上限**, 不是每个端点的上限。
        // 早前每个端点都拿满额, 实际销毁速率 = rate × 端点数 (20 个单元就是 20 倍),
        // 而且物品直接消失不可恢复 —— 必须按整体预算扣减。
        var budget = rate
        for (source in network.storages()) {
            if (budget <= 0) break
            val got = source.extract(template, budget) ?: continue
            budget -= got.second
        }
    }
}
