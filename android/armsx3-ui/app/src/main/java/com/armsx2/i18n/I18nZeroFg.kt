package com.armsx2.i18n

/** ZeroFG frame generation's strings, in every build (it needs nothing imported). [EN] merges them;
 *  the other languages have them in assets/i18n. */
internal val ZEROFG_STRINGS: Map<String, String> = mapOf(
    "perf.zerofg.title" to "ZeroFG Frame Generation",
    "perf.zerofg.label" to "Frames per game frame",
    "perf.zerofg.off" to "Off",
    "perf.zerofg.description" to "Adds frames between the ones the game draws: x2, x3 or x4, limited by the display refresh. While it is on, the experimental frame generation below stays off.",
)
