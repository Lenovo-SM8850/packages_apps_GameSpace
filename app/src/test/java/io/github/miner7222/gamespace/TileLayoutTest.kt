// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace

import io.github.miner7222.gamespace.gamebar.TileLayout

/** Standalone JVM checks of the dashboard tile rows. */
fun main() {
    // Empty.
    check(TileLayout.rows(emptyList<Int>(), 3, mirrored = false).isEmpty())
    check(TileLayout.rows(emptyList<Int>(), 3, mirrored = true).isEmpty())

    // Full rows.
    check(TileLayout.rows(listOf(1, 2, 3), 3, mirrored = false) == listOf(listOf(1, 2, 3)))
    check(TileLayout.rows(listOf(1, 2, 3), 3, mirrored = true) == listOf(listOf(3, 2, 1)))

    // A short last row pads on the side away from its first tile.
    check(TileLayout.rows(listOf(1, 2, 3, 4), 3, mirrored = false) ==
        listOf(listOf(1, 2, 3), listOf(4, null, null)))
    check(TileLayout.rows(listOf(1, 2, 3, 4), 3, mirrored = true) ==
        listOf(listOf(3, 2, 1), listOf(null, null, 4)))

    // One column looks the same both ways.
    check(TileLayout.rows(listOf(1, 2), 1, mirrored = false) == listOf(listOf(1), listOf(2)))
    check(TileLayout.rows(listOf(1, 2), 1, mirrored = true) == listOf(listOf(1), listOf(2)))

    // Row order and the order from the first tile on stay.
    val items = (1..11).toList()
    check(TileLayout.rows(items, 4, mirrored = false).flatten().filterNotNull() == items)
    check(TileLayout.rows(items, 4, mirrored = true).flatMap { it.asReversed() }.filterNotNull() == items)
    println("TILE_LAYOUT_OK")
}
