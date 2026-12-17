package com.infinity.dailygroupmessenger.bot.pythonengine

/**
 * Leases one of [size] runtime process slots per bot. A bot keeps its slot while it runs, prefers
 * the slot it last used (else the one its id hashes to) (so a restart lands on the same interpreter when that slot is free),
 * and otherwise takes the first free one. [lease] returns null when every slot is taken.
 */
class SlotPool(private val size: Int) {
    private val leases = HashMap<String, Int>()
    private val lastSlot = HashMap<String, Int>()

    init {
        require(size > 0) { "Slot pool needs at least one slot" }
    }

    @Synchronized
    fun lease(botId: String): Int? {
        leases[botId]?.let { return it }
        val taken = leases.values.toSet()
        val preferred = lastSlot[botId]?.takeIf { it in 0 until size } ?: Math.floorMod(botId.hashCode(), size)
        val slot = if (preferred !in taken) preferred else (0 until size).firstOrNull { it !in taken }
        if (slot != null) {
            leases[botId] = slot
            lastSlot[botId] = slot
        }
        return slot
    }

    @Synchronized
    fun release(botId: String) {
        leases.remove(botId)
    }

    @Synchronized
    fun inUse(): Int = leases.size
}
