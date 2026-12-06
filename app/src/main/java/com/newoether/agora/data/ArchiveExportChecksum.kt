package com.newoether.agora.data

import java.io.InputStream
import java.util.zip.CRC32

internal class SourceChecksum(val size: Long, val crc: Long)

/** Reads [input] to its end once to learn the size and CRC a stored entry must declare. */
internal fun checksumOf(input: InputStream, bufferSize: Int): SourceChecksum = input.use { stream ->
    val crc = CRC32()
    val buffer = ByteArray(bufferSize)
    var total = 0L
    while (true) {
        val count = stream.read(buffer)
        if (count < 0) break
        crc.update(buffer, 0, count)
        total += count
    }
    SourceChecksum(total, crc.value)
}
