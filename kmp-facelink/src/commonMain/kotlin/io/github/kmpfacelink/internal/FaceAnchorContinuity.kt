package io.github.kmpfacelink.internal

/** Tracks which platform anchor owns the current temporal history. */
internal class FaceAnchorContinuity<Id : Any>(private val resetHistory: () -> Unit) {
    private var activeId: Id? = null

    fun onUpdate(id: Id) {
        val previous = activeId
        activeId = id
        if (previous != null && previous != id) resetHistory()
    }

    fun onRemoval(id: Id): Boolean {
        if (id != activeId) return false
        activeId = null
        resetHistory()
        return true
    }
}
