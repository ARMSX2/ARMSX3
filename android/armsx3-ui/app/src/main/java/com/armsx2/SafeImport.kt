package com.armsx2

import java.io.File
import java.io.InputStream

/** Takes a file the player picked into the app's own storage without risking the one it replaces. */
object SafeImport {
    /**
     * Copy [open]'s stream over [dest]. It is written beside [dest] first and moved into place only
     * once all of it is there, so a copy that fails or turns out empty leaves [dest] as it was.
     * [beforeReplace] runs just before the move.
     */
    fun copy(dest: File, beforeReplace: () -> Unit = {}, open: () -> InputStream?): Boolean {
        val part = File(dest.parentFile, dest.name + ".part")
        return try {
            val copied = open()?.use { ins -> part.outputStream().use { ins.copyTo(it) } } ?: 0L
            if (copied > 0L) {
                beforeReplace()
                part.renameTo(dest)
            } else {
                false
            }
        } catch (_: Exception) {
            false
        } finally {
            part.delete()
        }
    }
}
