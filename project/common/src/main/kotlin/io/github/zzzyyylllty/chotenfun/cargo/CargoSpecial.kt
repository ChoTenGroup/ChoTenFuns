package io.github.zzzyyylllty.chotenfun.cargo

import net.momirealms.craftengine.core.block.BlockDefinition
import net.momirealms.craftengine.core.entity.player.InteractionResult
import net.momirealms.craftengine.core.plugin.config.ConfigSection
import net.momirealms.craftengine.core.world.context.UseOnContext
import net.momirealms.craftengine.libraries.nbt.CompoundTag
import net.momirealms.craftengine.libraries.nbt.ListTag
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import taboolib.module.ui.openMenu
import taboolib.module.ui.type.Chest

private fun saveTemplates(root: CompoundTag, list: List<String>) {
    val tags = ListTag()
    for (key in list) tags.addTag(tags.size, CompoundTag().also { it.putString("key", key) })
    root.put("templates", tags)
}

private fun loadTemplates(root: CompoundTag): List<String> {
    val tags = root.getList("templates") ?: return emptyList()
    return (0 until tags.size).mapNotNull { (tags.get(it) as? CompoundTag)?.getString("key", "")?.takeIf(String::isNotBlank) }
}

/** Wireless only operates with explicit templates and two distinct, usable cargo networks. */
class WirelessTransmitterBehavior(block: BlockDefinition, nodeType: CargoNodeType, linkDistance: Int, section: ConfigSection?) :
    CargoInteractiveBehavior(block, nodeType, linkDistance) {
    private val rate = section?.getInt("rate", 64)?.coerceAtLeast(1) ?: 64
    private val energyPerItem = section?.getLong("energy-per-item", 2L)?.coerceAtLeast(0) ?: 2L
    private val channels = ConcurrentHashMap<CargoNodeKey, String>()
    private val templates = ConcurrentHashMap<CargoNodeKey, List<String>>()

    override fun onCargoTick(key: CargoNodeKey) {
        val filters = templatesOf(key).takeIf { it.isNotEmpty() } ?: return
        val receiver = channels[key]?.let(WirelessChannels::receiver) ?: return
        val source = CargoNetworkManager.network(key)?.takeIf { it.isUsable } ?: return
        val target = CargoNetworkManager.network(receiver)?.takeIf { it.isUsable && it.identity != source.identity } ?: return
        val destinations = target.storages()
        var budget = rate
        for (from in source.storages()) for (to in destinations) for (filter in filters) {
            if (budget <= 0) return
            if (ContainerSlots.sameContainer(from.backingInventory(), to.backingInventory())) continue
            val moved = CargoTransfer.move(from, to, filter, budget, energyPerItem, key)
            if (moved > 0) ParticleToggle.work(receiver)
            budget -= moved
        }
    }

    fun setTemplates(key: CargoNodeKey, list: List<String>) {
        templates[key] = list.filter(String::isNotBlank).distinct().take(9)
        markChanged(key)
    }
    fun templatesOf(key: CargoNodeKey): List<String> = templates[key].orEmpty()
    fun channelOf(key: CargoNodeKey): String? = channels[key]
    fun setChannel(key: CargoNodeKey, channel: String) {
        if (channel.isBlank()) return
        channels[key] = channel
        markChanged(key)
    }
    override fun copySettings(key: CargoNodeKey) = templatesOf(key).mapIndexed { i, t -> "template-$i" to t }.toMap()
    override fun pasteSettings(key: CargoNodeKey, data: Map<String, String>) =
        setTemplates(key, (0..8).mapNotNull { data["template-$it"] })
    override fun onUse(player: Player, key: CargoNodeKey, context: UseOnContext): InteractionResult {
        CargoSpecialMenus.templates(player, key, "无线发射器模板 · 空模板不工作", 9,
            { templatesOf(key) }, { setTemplates(key, it) })
        return InteractionResult.SUCCESS_AND_CANCEL
    }
    override fun onNodeLoaded(key: CargoNodeKey) { channels.computeIfAbsent(key) { UUID.randomUUID().toString() } }
    override fun onNodeUnloaded(key: CargoNodeKey) { channels.remove(key); templates.remove(key) }
    override fun saveExtra(root: CompoundTag, key: CargoNodeKey) {
        channels[key]?.let { root.putString("channel", it) }
        saveTemplates(root, templatesOf(key))
    }
    override fun loadExtra(root: CompoundTag, key: CargoNodeKey) {
        root.getString("channel", "").takeIf(String::isNotBlank)?.let { channels[key] = it }
        templates[key] = loadTemplates(root)
    }
}

class WirelessReceiverBehavior(block: BlockDefinition, nodeType: CargoNodeType, linkDistance: Int, section: ConfigSection?) :
    CargoInteractiveBehavior(block, nodeType, linkDistance) {
    private val channels = ConcurrentHashMap<CargoNodeKey, String>()
    override fun onCargoTick(key: CargoNodeKey) {}
    override fun onNodeLoaded(key: CargoNodeKey) {
        WirelessChannels.register(channels.computeIfAbsent(key) { UUID.randomUUID().toString() }, key)
    }
    override fun onNodeUnloaded(key: CargoNodeKey) { channels.remove(key)?.let { WirelessChannels.unregister(it, key) } }
    fun channelOf(key: CargoNodeKey): String? = channels[key]
    fun setChannel(key: CargoNodeKey, channel: String) {
        if (channel.isBlank()) return
        channels.put(key, channel)?.let { WirelessChannels.unregister(it, key) }
        WirelessChannels.register(channel, key)
        markChanged(key)
    }
    override fun onUse(player: Player, key: CargoNodeKey, context: UseOnContext): InteractionResult {
        player.sendMessage("§7无线频道: ${channelOf(key)} · 使用配置器潜行右键复制，然后右键发射器配对")
        return InteractionResult.SUCCESS_AND_CANCEL
    }
    override fun saveExtra(root: CompoundTag, key: CargoNodeKey) { channels[key]?.let { root.putString("channel", it) } }
    override fun loadExtra(root: CompoundTag, key: CargoNodeKey) {
        root.getString("channel", "").takeIf(String::isNotBlank)?.let { saved ->
            channels.put(key, saved)?.let { WirelessChannels.unregister(it, key) }
            WirelessChannels.register(saved, key)
        }
    }
}

object WirelessChannels {
    private val receivers = ConcurrentHashMap<String, CargoNodeKey>()
    fun register(channel: String, key: CargoNodeKey) { receivers[channel] = key }
    fun unregister(channel: String, key: CargoNodeKey) { receivers.remove(channel, key) }
    fun receiver(channel: String): CargoNodeKey? = receivers[channel]
    /** Compatibility helper; actual wireless delivery uses the receiver's cargo network. */
    fun receiverContainer(receiver: CargoNodeKey): VanillaContainerStorage? {
        for (dir in CargoInjectorBehavior.FACES) VanillaContainerStorage.at(CargoNodeKey(receiver.worldId,
            receiver.x + dir[0], receiver.y + dir[1], receiver.z + dir[2]))?.let { return it }
        return null
    }
    val receiverCount: Int get() = receivers.size
}

/** Legacy command/API compatibility only. Item blueprints never depend on this cache. */
object BlueprintRegistry {
    private val blueprints = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 10_000
    }
    @Synchronized fun put(uuid: String, recipeId: String) { blueprints[uuid] = recipeId }
    @Synchronized fun recipeId(uuid: String): String? = blueprints[uuid]
    @Synchronized fun remove(uuid: String) { blueprints.remove(uuid) }
    val size: Int @Synchronized get() = blueprints.size
}

class RecipeEncoderBehavior(block: BlockDefinition, nodeType: CargoNodeType, linkDistance: Int, section: ConfigSection?) :
    CargoInteractiveBehavior(block, nodeType, linkDistance) {
    override fun onCargoTick(key: CargoNodeKey) {}
    override fun onUse(player: Player, key: CargoNodeKey, context: UseOnContext): InteractionResult {
        CargoSpecialMenus.crafting(player, key, true)
        return InteractionResult.SUCCESS_AND_CANCEL
    }
}

/** Persistent blueprint slot + dedicated outputs. Never publishes a partially fitted recipe. */
class AutoCrafterBehavior(block: BlockDefinition, nodeType: CargoNodeType, linkDistance: Int, section: ConfigSection?,
                          private val reserve: Boolean) : CargoInteractiveBehavior(block, nodeType, linkDistance) {
    private val energyPerCraft = section?.getLong("energy-per-craft", 50L)?.coerceAtLeast(0) ?: 50L
    private val inventories = ConcurrentHashMap<CargoNodeKey, Inventory>()
    private val commandPlans = ConcurrentHashMap<CargoNodeKey, CargoCraftPlan>()
    private val outputs = (1..53).toList()

    override fun createStorage(key: CargoNodeKey): CargoStorage {
        val inv = Bukkit.createInventory(null, 54, "自动合成机缓冲")
        inventories[key] = inv
        return CargoBufferStorage("crafter@$key", CargoPort(inv, outputs, { emptyList() }, { markChanged(key) }),
            { inventories[key] === inv })
    }

    override fun onCargoTick(key: CargoNodeKey) {
        val inv = inventories[key] ?: return
        val plan = CargoBlueprints.read(inv.getItem(0)) ?: commandPlans[key] ?: return
        val network = CargoNetworkManager.network(key)?.takeIf { it.isUsable } ?: return
        // The reserve machine's primary result has exactly one stack of buffer capacity.
        val packed = CargoCraftTransaction.pack(CargoCrafting.contents(inv, outputs), plan.products, CargoCrafting::maxStack) { index ->
            if (!reserve) outputs.indices.toList() else if (index == 0) listOf(0) else (1 until outputs.size).toList()
        } ?: return
        if (energyPerCraft > 0 && CargoTransfer.availableEnergy(key) < energyPerCraft) return
        val endpoints = network.storages().filter { it.backingInventory() !== inv }
        if (CargoCraftTransaction.execute(plan.ingredients, CargoCrafting.sources(endpoints),
                pay = { energyPerCraft == 0L || CargoTransfer.drawEnergy(key, energyPerCraft) == energyPerCraft },
                emergencyRefund = { item, n -> CargoCrafting.drop(key, item, n) }) {
                CargoCrafting.apply(inv, outputs, packed)
                markChanged(key)
            }) ParticleToggle.work(key)
    }

    override fun onUse(player: Player, key: CargoNodeKey, context: UseOnContext): InteractionResult {
        val inv = inventories[key] ?: return InteractionResult.SUCCESS_AND_CANCEL
        val held = player.inventory.itemInMainHand
        if (CargoBlueprints.read(held) != null) {
            val old = inv.getItem(0)?.clone()
            inv.setItem(0, held.clone().also { it.amount = 1 })
            held.amount -= 1
            commandPlans.remove(key)
            if (old != null) CargoCrafting.give(player, old)
            markChanged(key)
            player.sendMessage("§a已安装编码蓝图")
        }
        player.openMenu<Chest>(if (reserve) "自动合成机 · 预留一组" else "自动合成机") {
            rows(6)
            handLocked(false)
            onBuild { _, display -> for (i in 0..53) display.setItem(i, inv.getItem(i)?.clone()) }
            onClick(lock = true) { e ->
                val click = e.clickEventOrNull() ?: return@onClick
                if (CargoBlockBehaviorRegistry.behaviorAt(key) !== this@AutoCrafterBehavior || inventories[key] !== inv) return@onClick
                if (click.rawSlot !in 0..53 || click.click !in listOf(org.bukkit.event.inventory.ClickType.LEFT,
                        org.bukkit.event.inventory.ClickType.RIGHT)) return@onClick
                val stack = inv.getItem(click.rawSlot)?.clone()
                if (stack != null) {
                    inv.setItem(click.rawSlot, null)
                    CargoCrafting.give(player, stack)
                    markChanged(key)
                }
                for (i in 0..53) e.inventory.setItem(i, inv.getItem(i)?.clone())
            }
        }
        return InteractionResult.SUCCESS_AND_CANCEL
    }

    /** Command compatibility: snapshot the recipe immediately, including its byproduct. */
    fun setRecipe(key: CargoNodeKey, recipeId: String) {
        val plan = CargoCrafting.machinePlan(recipeId) ?: return
        ejectBlueprint(key)
        commandPlans[key] = plan
        markChanged(key)
    }
    fun recipeOf(key: CargoNodeKey): String? = CargoBlueprints.read(inventories[key]?.getItem(0))?.label ?: commandPlans[key]?.label
    fun clearRecipe(key: CargoNodeKey) {
        commandPlans.remove(key)
        ejectBlueprint(key)
        markChanged(key)
    }
    private fun ejectBlueprint(key: CargoNodeKey) {
        val inv = inventories[key] ?: return
        val item = inv.getItem(0) ?: return
        val loc = key.block()?.location?.add(0.5, 1.0, 0.5) ?: return
        inv.setItem(0, null)
        loc.world.dropItemNaturally(loc, item)
    }
    override fun onNodeRemoved(key: CargoNodeKey) { inventories[key]?.let { dropCargoInventory(key, it) } }
    override fun onNodeUnloaded(key: CargoNodeKey) {
        inventories.remove(key)
        commandPlans.remove(key)
    }
    override fun saveExtra(root: CompoundTag, key: CargoNodeKey) {
        inventories[key]?.let { inv -> CargoUnitStorage({ inv }, CargoUnitVariant()).save(root) }
        commandPlans[key]?.let { root.putString("encoded-recipe", CargoBlueprints.serialize(it)) }
    }
    override fun loadExtra(root: CompoundTag, key: CargoNodeKey) {
        inventories[key]?.let { inv -> CargoUnitStorage({ inv }, CargoUnitVariant()).load(root) }
        CargoBlueprints.deserialize(root.getString("encoded-recipe", ""))?.let { commandPlans[key] = it }
        if (commandPlans[key] == null) CargoCrafting.machinePlan(root.getString("recipe", ""))?.let { commandPlans[key] = it }
    }
}

/** Per-position, explicit template; destroys exactly one complete max-sized stack or nothing. */
class CargoDestroyerBehavior(block: BlockDefinition, nodeType: CargoNodeType, linkDistance: Int, section: ConfigSection?) :
    CargoInteractiveBehavior(block, nodeType, linkDistance) {
    private val initialTemplate = section?.getString("template", "")?.takeIf(String::isNotBlank)
    private val templates = ConcurrentHashMap<CargoNodeKey, List<String>>()
    fun templatesOf(key: CargoNodeKey): List<String> = templates[key] ?: listOfNotNull(initialTemplate)
    fun setTemplates(key: CargoNodeKey, list: List<String>) { templates[key] = list.filter(String::isNotBlank).take(1); markChanged(key) }
    override fun onCargoTick(key: CargoNodeKey) {
        val template = templatesOf(key).firstOrNull() ?: return
        val count = CargoCrafting.maxStack(template).takeIf { it > 0 } ?: return
        val network = CargoNetworkManager.network(key)?.takeIf { it.isUsable } ?: return
        if (CargoCraftTransaction.execute(listOf(CraftAmount(template, count)), CargoCrafting.sources(network.storages()),
                emergencyRefund = { item, n -> CargoCrafting.drop(key, item, n) }, commit = {})) ParticleToggle.work(key)
    }
    override fun onUse(player: Player, key: CargoNodeKey, context: UseOnContext): InteractionResult {
        CargoSpecialMenus.templates(player, key, "清除器模板 · 每次销毁完整一组", 1,
            { templatesOf(key) }, { setTemplates(key, it) })
        return InteractionResult.SUCCESS_AND_CANCEL
    }
    override fun copySettings(key: CargoNodeKey) = templatesOf(key).mapIndexed { i, t -> "template-$i" to t }.toMap()
    override fun pasteSettings(key: CargoNodeKey, data: Map<String, String>) = setTemplates(key, listOfNotNull(data["template-0"]))
    override fun saveExtra(root: CompoundTag, key: CargoNodeKey) = saveTemplates(root, templatesOf(key))
    override fun loadExtra(root: CompoundTag, key: CargoNodeKey) { templates[key] = loadTemplates(root).take(1) }
    override fun onNodeUnloaded(key: CargoNodeKey) { templates.remove(key) }
}
