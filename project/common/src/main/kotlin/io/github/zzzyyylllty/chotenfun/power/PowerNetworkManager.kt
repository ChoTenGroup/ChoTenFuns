package io.github.zzzyyylllty.chotenfun.power

import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Owns the in-memory topology. CE callbacks only mutate this index and mark it dirty.
 * Graph calculation works on immutable snapshots and can therefore run asynchronously.
 */
class PowerNetworkManager(
    private val edgePolicy: PowerEdgePolicy = EuclideanPowerEdgePolicy,
    /** 每个活跃电网的基础储能容量 (来自中枢，可被 config 覆盖)。 */
    hubBaseCapacity: Long = 0L
) {
    @Volatile
    var hubBaseCapacity: Long = hubBaseCapacity
        private set

    /** reload 时同步中枢基础容量 (无需重建拓扑服务)。 */
    fun setHubBaseCapacity(capacity: Long) {
        hubBaseCapacity = capacity.coerceAtLeast(0L)
    }

    private val lock = ReentrantReadWriteLock()
    private val nodes = LinkedHashMap<PowerNodeKey, PowerNode>()
    private val dirtyNodes = LinkedHashSet<PowerNodeKey>()
    private val networks = LinkedHashMap<Long, PowerNetworkSnapshot>()
    private val networkByNode = HashMap<PowerNodeKey, PowerNetworkSnapshot>()
    private var revision = 0L

    fun register(node: PowerNode) {
        lock.write {
            val old = nodes.put(node.key, node)
            if (old != node) {
                revision++
                dirtyNodes.add(node.key)
            }
        }
    }

    fun unregister(key: PowerNodeKey) {
        lock.write {
            if (nodes.remove(key) != null) {
                revision++
                dirtyNodes.add(key)
                networkByNode.remove(key)
            }
        }
    }

    fun markDirty(key: PowerNodeKey) {
        lock.write { dirtyNodes.add(key) }
    }

    fun markAllDirty() {
        lock.write { dirtyNodes.addAll(nodes.keys) }
    }

    fun restoreDirty(snapshot: PowerTopologySnapshot) {
        lock.write { dirtyNodes.addAll(snapshot.nodes.map { it.key }) }
    }

    fun hasDirtyNodes(): Boolean = lock.read { dirtyNodes.isNotEmpty() }

    fun snapshotIfDirty(): PowerTopologySnapshot? = lock.write {
        if (dirtyNodes.isEmpty()) return@write null
        dirtyNodes.clear()
        PowerTopologySnapshot(revision, nodes.values.toList())
    }

    /**
     * 应用一轮拓扑结果, 返回结果是否仍是最新 (revision 未变)。
     *
     * 过时的结果也照样应用 (调用方随后标脏重算): 整体丢弃的话, 节点持续增删
     * (跑图导致区块反复加载/卸载) 时每轮都会过时, 网络会永远停在旧快照上。
     * 过时结果里已注销的节点在下一轮重算前也不会被 networkByNode 命中。
     */
    fun apply(result: PowerTopologyResult): Boolean = lock.write {
        val fresh = result.revision == revision
        networks.clear()
        networkByNode.clear()
        for (network in result.networks) {
            networks[network.id] = network
            network.nodes.forEach { if (fresh || it in nodes) networkByNode[it] = network }
        }
        fresh
    }

    fun node(key: PowerNodeKey): PowerNode? = lock.read { nodes[key] }

    fun network(key: PowerNodeKey): PowerNetworkSnapshot? = lock.read { networkByNode[key] }

    fun networks(): List<PowerNetworkSnapshot> = lock.read { networks.values.toList() }

    fun nodeCount(): Int = lock.read { nodes.size }

    fun clear() = lock.write {
        nodes.clear()
        dirtyNodes.clear()
        networks.clear()
        networkByNode.clear()
        revision++
    }

    fun currentRevision(): Long = lock.read { revision }

    fun calculate(snapshot: PowerTopologySnapshot): PowerTopologyResult {
        val orderedNodes = snapshot.nodes.sortedWith(compareBy({ it.key.worldId }, { it.key.x }, { it.key.y }, { it.key.z }))
        val hasResolverNodes = orderedNodes.any { PowerConnectionResolvers.resolverFor(it.type) != null }
        // Spatial pruning: bucket nodes by max edge distance so neighbor lookup
        // stays local instead of scanning every node pair (O(N²)).
        val maxDistance = orderedNodes.maxOfOrNull { it.powerDistance } ?: 0
        val adjacency: Map<PowerNode, Set<PowerNode>> = if (maxDistance == 0 && !hasResolverNodes) {
            orderedNodes.associateWith { emptySet() }
        } else {
            val byKey = orderedNodes.associateBy { it.key }
            val byWorld = if (hasResolverNodes) orderedNodes.groupBy { it.key.worldId } else emptyMap()
            val buckets = HashMap<Pair<Long, Long>, MutableList<PowerNode>>()
            if (maxDistance > 0) {
                for (node in orderedNodes) {
                    val cell = bucketOf(node.key, maxDistance)
                    buckets.getOrPut(cell) { ArrayList() }.add(node)
                }
            }
            orderedNodes.associateWith { node ->
                val resolver = PowerConnectionResolvers.resolverFor(node.type)
                when {
                    // Types with a registered geometry resolver (planar/solid
                    // matrix, remote) get their edges from the extension instead
                    // of the inclusive-distance policy. Their semantics are not
                    // bounded by powerDistance (a remote connector is directional
                    // long-range), so pruning candidates to the spatial radius
                    // would silently drop legal neighbors: resolvers see every
                    // node in the same world instead.
                    resolver != null ->
                        resolver.resolveConnections(node, byWorld[node.key.worldId].orEmpty())
                            .mapNotNull { byKey[it] }
                            .toSet()
                    // distance 0 nodes can only pair with an identical position;
                    // no bucket scan needed (cellSize would be 0).
                    maxDistance == 0 -> emptySet()
                    else -> {
                        val radius = ceilDiv(node.powerDistance, maxDistance)
                        val candidates = neighborCandidates(node, buckets, radius, maxDistance)
                        candidates.filter { it !== node && edgePolicy.connects(node, it) }.toSet()
                    }
                }
            }
        }
        val remaining = orderedNodes.toMutableSet()
        val results = ArrayList<PowerNetworkSnapshot>()
        var networkId = 1L
        while (remaining.isNotEmpty()) {
            val start = remaining.minWithOrNull(compareBy({ it.key.worldId }, { it.key.x }, { it.key.y }, { it.key.z }))
                ?: break  // 不应该发生，因为 remaining.isNotEmpty()
            val component = LinkedHashSet<PowerNode>()
            val queue = ArrayDeque<PowerNode>()
            queue.add(start)
            remaining.remove(start)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                component.add(node)
                for (neighbor in adjacency[node].orEmpty()) {
                    if (remaining.remove(neighbor)) queue.addLast(neighbor)
                }
            }
            val hubCount = component.count { it.type == PowerNodeType.HUB }
            val status = when {
                hubCount > 1 -> PowerNetworkStatus.HUB_CONFLICT
                hubCount == 0 -> PowerNetworkStatus.MISSING_HUB
                else -> PowerNetworkStatus.ACTIVE
            }
            // 电网能量聚合: 发电机注入速率 + 电容储能 (活跃电网才有意义, 但值始终计算,
            // 让缺中枢/多中枢的网络在调试输出里也能展示理论容量)。
            var generation = 0L
            var capacity = 0L
            for (node in component) {
                generation += node.generationRate
                capacity += node.energyCapacity
            }
            if (status == PowerNetworkStatus.ACTIVE) capacity += hubBaseCapacity
            val keys = component.mapTo(LinkedHashSet()) { it.key }
            // Stable across recomputes: the smallest node key identifies the network.
            val identity = keys.minOf { it.toString() }
            results += PowerNetworkSnapshot(networkId++, keys, hubCount, status, snapshot.revision, identity, generation, capacity)
        }
        return PowerTopologyResult(snapshot.revision, results)
    }

    private fun bucketOf(key: PowerNodeKey, cellSize: Int): Pair<Long, Long> {
        val cellX = floorDiv(key.x, cellSize)
        val cellZ = floorDiv(key.z, cellSize)
        return cellX to cellZ
    }

    private fun neighborCandidates(
        node: PowerNode,
        buckets: Map<Pair<Long, Long>, List<PowerNode>>,
        cellRadius: Int,
        cellSize: Int
    ): List<PowerNode> {
        val centerX = floorDiv(node.key.x, cellSize)
        val centerZ = floorDiv(node.key.z, cellSize)
        val candidates = ArrayList<PowerNode>()
        for (dx in -cellRadius..cellRadius) {
            for (dz in -cellRadius..cellRadius) {
                candidates += buckets[centerX + dx to centerZ + dz].orEmpty()
            }
        }
        return candidates
    }

    private fun floorDiv(value: Int, divisor: Int): Long = Math.floorDiv(value.toLong(), divisor.toLong())

    private fun ceilDiv(value: Int, divisor: Int): Int {
        if (divisor == 0) return 0
        return -Math.floorDiv(-value, divisor)
    }
}
