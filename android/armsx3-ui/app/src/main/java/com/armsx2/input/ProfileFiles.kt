package com.armsx2.input

import java.util.zip.CRC32

/** File names for the controller and touch profiles kept in the inputprofiles folder. */
object ProfileFiles {
    private const val MAX_READABLE = 60

    /**
     * The file for the profile called [name]: the name as far as every storage can spell it, then a
     * checksum of the whole name. Without the checksum, two names in another alphabet with the same
     * number of letters were the same row of underscores, and "GT" and "gt" are one file on a
     * phone's storage, so one profile overwrote the other's file.
     */
    fun nameFor(name: String, suffix: String): String {
        val readable = name.replace(Regex("[^A-Za-z0-9 _.-]"), "_").take(MAX_READABLE)
        val sum = CRC32().apply { update(name.toByteArray(Charsets.UTF_8)) }.value
        return "$readable-%08x$suffix".format(java.util.Locale.ROOT, sum)
    }
}
