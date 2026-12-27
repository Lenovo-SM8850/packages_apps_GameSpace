// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace

import io.github.miner7222.gamespace.gamebar.FpsGraphScale

/** Standalone JVM checks of the frame rate graph's axis. */
fun main() {
    check(FpsGraphScale.top(null) == 60)
    check(FpsGraphScale.top(0f) == 30)
    check(FpsGraphScale.top(30f) == 30)
    check(FpsGraphScale.top(59.9f) == 60)
    check(FpsGraphScale.top(60f) == 60)
    check(FpsGraphScale.top(61f) == 90)
    check(FpsGraphScale.top(121f) == 144)
    check(FpsGraphScale.top(165f) == 165)
    check(FpsGraphScale.top(166f) == 180)
    check(FpsGraphScale.top(200f) == 210)

    check(FpsGraphScale.ticks(60) == listOf(60, 30, 0))
    check(FpsGraphScale.ticks(165) == listOf(165, 82, 0))
    println("FPS_GRAPH_SCALE_OK")
}
