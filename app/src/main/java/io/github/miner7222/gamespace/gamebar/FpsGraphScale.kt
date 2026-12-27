// SPDX-License-Identifier: Apache-2.0

package io.github.miner7222.gamespace.gamebar

import kotlin.math.ceil

/** The value axis of the frame rate graph. */
object FpsGraphScale {
    private val TOPS = listOf(30, 60, 90, 120, 144, 165)

    /**
     * The axis top: the first of 30, 60, 90, 120, 144 and 165 at or above [max], then the next
     * multiple of 30; 60 when there is no data.
     */
    fun top(max: Float?): Int {
        if (max == null) return 60
        return TOPS.firstOrNull { it >= max } ?: (ceil(max / 30f).toInt() * 30)
    }

    /** The values that get a line and a number, from the top down. */
    fun ticks(top: Int): List<Int> = listOf(top, top / 2, 0)
}
