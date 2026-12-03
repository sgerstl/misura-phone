package com.misura.phone.voice.live

/**
 * Which of the voice's items were heard to their end on the headset (Codex audit P1-2). Every route change, and every write or check
 * made while the sound is not on the headset, bumps one route generation; an item counts only if the generation is the one it saw at
 * its first frame, none of its frames went out muted, and the playhead passed its last frame. Not thread-safe: the caller holds one
 * lock around every call, so a route loss can never fall between a mute and an acknowledgement.
 */
internal class PlayProof {
    private class Item { var route = -1; var last = -1L; var muted = false; var heard: (() -> Unit)? = null }
    private var route = 0
    private val items = HashMap<String, Item>()

    /** Frames of [id] up to [last] were written, [there] = with the sound on the headset. */
    fun wrote(id: String, last: Long, there: Boolean) {
        if (!there) route++
        val i = items.getOrPut(id) { Item() }
        if (i.route < 0) i.route = route
        if (!there) i.muted = true
        i.last = last
    }
    /** Android said the route changed (away, or back: either way something may have played elsewhere). */
    fun routeChanged() { route++ }
    /** No more audio comes for [id]; [heard] once it played out whole on the headset. */
    fun ended(id: String, heard: () -> Unit) { items.getOrPut(id) { Item() }.heard = heard }
    /** Talked over: nothing so far was heard out. */
    fun cut() { items.clear() }
    /** Items whose every frame [head] passed ([queued] still being written are not over): the callbacks of those heard whole. */
    fun due(head: Long, queued: Set<String>, there: Boolean): List<() -> Unit> {
        if (!there) route++
        val over = items.filter { (id, i) -> i.heard != null && i.last >= 0 && id !in queued && head >= i.last }
        over.keys.forEach { items.remove(it) }
        return over.values.filter { !it.muted && it.route == route }.mapNotNull { it.heard }
    }
}
