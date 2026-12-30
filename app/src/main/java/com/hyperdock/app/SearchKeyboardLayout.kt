package com.hyperdock.app

/** Pure layout arithmetic shared by measurement and the hit-test/draw rectangles. */
internal object SearchKeyboardLayout {
    fun sheetHeightPx(displayHeightPx: Float, density: Float, safeBottomPx: Float,
                      fixedHeaderDp: Float, gapDp: Float, targetRowDp: Float,
                      minRowDp: Float, targetBottomDp: Float, minBottomDp: Float,
                      shadowDp: Float): Float {
        val fixed = (fixedHeaderDp + gapDp * 3f) * density + safeBottomPx
        val desired = fixed + (targetRowDp * 4f + targetBottomDp) * density
        val minimum = fixed + (minRowDp * 4f + minBottomDp) * density
        val cap = (displayHeightPx * 0.60f).coerceAtLeast(minimum)
            .coerceAtMost((displayHeightPx - shadowDp * density).coerceAtLeast(0f))
        return desired.coerceAtMost(cap).coerceAtLeast(0f)
    }

    fun rowHeightPx(availablePx: Float, density: Float, gapDp: Float, targetRowDp: Float,
                    targetBottomDp: Float, minBottomDp: Float): Float {
        val gap = gapDp * density
        val remaining = (availablePx - gap * 3f).coerceAtLeast(0f)
        val minimumPadding = (minBottomDp * density).coerceAtMost(remaining)
        val bottomPadding = (remaining - targetRowDp * density * 4f)
            .coerceIn(minimumPadding, (targetBottomDp * density).coerceAtLeast(minimumPadding))
        return ((remaining - bottomPadding) / 4f).coerceIn(0f, targetRowDp * density)
    }
}
