// SPDX-License-Identifier: Apache-2.0

package io.github.miner7222.gamespace.gamebar

/** Places the dashboard tiles in rows. */
object TileLayout {
    /** Rows of [columns]; mirrored rows run right to left and pad on the left. null = empty cell. */
    fun <T : Any> rows(items: List<T>, columns: Int, mirrored: Boolean): List<List<T?>> =
        items.chunked(columns).map { row ->
            List(columns) { cell -> row.getOrNull(if (mirrored) columns - 1 - cell else cell) }
        }
}
