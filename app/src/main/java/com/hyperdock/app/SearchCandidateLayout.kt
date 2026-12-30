package com.hyperdock.app

/** Shared geometry for the horizontally scrolling candidate row. */
internal object SearchCandidateLayout {
    fun origin(width: Float, count: Int, slot: Float, gutter: Float): Float =
        ((width - count * slot) / 2f).coerceAtLeast(gutter)
    fun maxOffset(width: Float, count: Int, slot: Float, gutter: Float): Float =
        if (count <= 0) 0f else (count * slot + gutter * 2f - width).coerceAtLeast(0f)
    fun indexAt(x: Float, width: Float, count: Int, slot: Float, gutter: Float, offset: Float): Int {
        if (count <= 0 || slot <= 0f || x < gutter || x >= width - gutter) return -1
        val localX = x - origin(width, count, slot, gutter) + offset
        if (localX < 0f || localX >= count * slot) return -1
        return (localX / slot).toInt()
    }
}
