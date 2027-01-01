package com.github.yeicor.dockerdroid

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Minimal streaming POSIX/ustar tar writer and reader used for the app-side
 * workspace part of full backups. It supports regular files, directories,
 * symlinks and GNU long names. Special files are not archived.
 */
internal class TarWriter(private val out: OutputStream) {
    private val nowSeconds: Long = System.currentTimeMillis() / 1000L

    fun directory(name: String, mode: Int, mtimeMillis: Long) {
        val entryName = name.trimEnd('/') + "/"
        writeHeader(
            name = entryName,
            linkName = "",
            mode = mode,
            size = 0L,
            type = '5',
            mtimeSeconds = mtimeSeconds(mtimeMillis),
        )
    }

    fun symlink(name: String, target: String, mtimeMillis: Long) {
        writeHeader(
            name = name,
            linkName = target,
            mode = 511,
            size = 0L,
            type = '2',
            mtimeSeconds = mtimeSeconds(mtimeMillis),
        )
    }

    fun file(name: String, mode: Int, size: Long, mtimeMillis: Long, input: InputStream) {
        if (size < 0) throw IOException("Invalid tar file size")
        writeHeader(
            name = name,
            linkName = "",
            mode = mode,
            size = size,
            type = '0',
            mtimeSeconds = mtimeSeconds(mtimeMillis),
        )
        var remaining = size
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            val want = minOf(remaining, buffer.size.toLong()).toInt()
            val read = input.read(buffer, 0, want)
            if (read < 0) throw EOFException("File ended while archiving $name")
            if (read == 0) continue
            out.write(buffer, 0, read)
            remaining -= read
        }
        writePadding(size)
    }

    /** Writes the end-of-archive marker without closing the underlying stream. */
    fun finish() {
        out.write(ByteArray(1024))
        out.flush()
    }

    private fun mtimeSeconds(millis: Long): Long =
        if (millis > 0) millis / 1000L else nowSeconds

    private fun writeHeader(
        name: String,
        linkName: String,
        mode: Int,
        size: Long,
        type: Char,
        mtimeSeconds: Long,
    ) {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val linkBytes = linkName.toByteArray(Charsets.UTF_8)
        if (nameBytes.size > 100) writeLongMetadata('L', nameBytes)
        if (linkBytes.size > 100) writeLongMetadata('K', linkBytes)
        val block = ByteArray(512)
        copyField(block, 0, 100, nameBytes)
        copyField(block, 157, 100, linkBytes)
        putOctal(block, 100, 8, mode.toLong())
        putOctal(block, 108, 8, 0L)
        putOctal(block, 116, 8, 0L)
        putOctal(block, 124, 12, size)
        putOctal(block, 136, 12, mtimeSeconds)
        putOctal(block, 329, 8, 0L)
        putOctal(block, 337, 8, 0L)
        for (index in 148 until 156) block[index] = ' '.code.toByte()
        block[156] = type.code.toByte()
        "ustar".forEachIndexed { i, ch -> block[257 + i] = ch.code.toByte() }
        block[262] = 0
        block[263] = '0'.code.toByte()
        block[264] = '0'.code.toByte()
        var sum = 0L
        for (byte in block) sum += (byte.toInt() and 0xff)
        putOctal(block, 148, 7, sum)
        block[155] = ' '.code.toByte()
        out.write(block)
    }

    private fun writeLongMetadata(type: Char, data: ByteArray) {
        val payloadSize = data.size + 1
        val block = ByteArray(512)
        copyField(block, 0, 100, "././@LongLink".toByteArray(Charsets.US_ASCII))
        putOctal(block, 100, 8, 420)
        putOctal(block, 108, 8, 0L)
        putOctal(block, 116, 8, 0L)
        putOctal(block, 124, 12, payloadSize.toLong())
        putOctal(block, 136, 12, nowSeconds)
        putOctal(block, 329, 8, 0L)
        putOctal(block, 337, 8, 0L)
        for (index in 148 until 156) block[index] = ' '.code.toByte()
        block[156] = type.code.toByte()
        "ustar".forEachIndexed { i, ch -> block[257 + i] = ch.code.toByte() }
        block[262] = 0
        block[263] = '0'.code.toByte()
        block[264] = '0'.code.toByte()
        var sum = 0L
        for (byte in block) sum += (byte.toInt() and 0xff)
        putOctal(block, 148, 7, sum)
        block[155] = ' '.code.toByte()
        out.write(block)
        out.write(data)
        out.write(0)
        writePadding(payloadSize.toLong())
    }

    private fun copyField(block: ByteArray, offset: Int, length: Int, value: ByteArray) {
        val count = minOf(value.size, length)
        System.arraycopy(value, 0, block, offset, count)
    }

    private fun putOctal(block: ByteArray, offset: Int, length: Int, value: Long) {
        if (value < 0) throw IOException("Negative tar header value")
        val digits = length - 1
        val max = if (digits * 3 >= 63) Long.MAX_VALUE else (1L shl (digits * 3)) - 1L
        if (value > max) throw IOException("Tar header value is too large")
        val text = value.toString(8).padStart(digits, '0')
        for (i in 0 until digits) block[offset + i] = text[i].code.toByte()
        block[offset + digits] = 0
    }

    private fun writePadding(size: Long) {
        val pad = ((512 - (size % 512)) % 512).toInt()
        if (pad > 0) out.write(ByteArray(pad))
    }
}

internal data class TarEntry(
    val name: String,
    val type: Char,
    val mode: Int,
    val size: Long,
    val mtimeSeconds: Long,
    val linkName: String,
)

internal class TarReader(private val input: InputStream) {
    private var remaining = 0L
    private var padding = 0
    private var pendingLongName: String? = null
    private var pendingLongLink: String? = null
    private var ended = false

    fun next(): TarEntry? {
        skipEntryData()
        if (ended) return null
        while (true) {
            val header = ByteArray(512)
            val read = readHeader(header)
            if (read == 0) {
                ended = true
                return null
            }
            if (header.all { it.toInt() == 0 }) {
                ended = true
                return null
            }
            verifyChecksum(header)
            var type = header[156].toInt().toChar()
            if (type == '\u0000') type = '0'
            val size = parseNumber(header, 124, 12)
            if (size < 0) throw IOException("Invalid tar entry size")
            val mode = parseNumber(header, 100, 8).toInt()
            val mtime = parseNumber(header, 136, 12)
            when (type) {
                'L' -> {
                    pendingLongName = readMetadataText(size)
                    continue
                }
                'K' -> {
                    pendingLongLink = readMetadataText(size)
                    continue
                }
                'x', 'g', 'X' -> throw IOException("Unsupported extended tar header")
            }
            val name = pendingLongName ?: readString(header, 0, 100)
            val link = pendingLongLink ?: readString(header, 157, 100)
            pendingLongName = null
            pendingLongLink = null
            remaining = size
            padding = ((512 - (size % 512)) % 512).toInt()
            return TarEntry(name, type, mode, size, mtime, link)
        }
    }

    /** Reads decompressed entry content; returns -1 at the end of the entry. */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (remaining <= 0) return -1
        val want = minOf(remaining, length.toLong()).toInt()
        val read = input.read(buffer, offset, want)
        if (read < 0) throw EOFException("Unexpected end of tar entry")
        remaining -= read
        return read
    }

    private fun readMetadataText(size: Long): String {
        if (size < 0 || size > MAX_METADATA_BYTES) {
            throw IOException("Tar metadata entry is too large")
        }
        remaining = size
        padding = ((512 - (size % 512)) % 512).toInt()
        val bytes = ByteArray(size.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val read = read(bytes, offset, bytes.size - offset)
            if (read < 0) throw EOFException("Unexpected end of tar metadata")
            offset += read
        }
        skipPadding()
        remaining = 0
        padding = 0
        return String(bytes, Charsets.UTF_8).trimEnd('\u0000')
    }

    private fun skipEntryData() {
        if (remaining > 0) {
            val buffer = ByteArray(8 * 1024)
            while (remaining > 0) {
                val read = read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (read < 0) throw EOFException("Unexpected end of tar entry")
            }
        }
        skipPadding()
        remaining = 0
        padding = 0
    }

    private fun skipPadding() {
        val buffer = ByteArray(8 * 1024)
        var left = padding
        while (left > 0) {
            val read = input.read(buffer, 0, minOf(left, buffer.size))
            if (read < 0) throw EOFException("Unexpected end of tar padding")
            left -= read
        }
    }

    private fun readHeader(header: ByteArray): Int {
        var total = 0
        while (total < header.size) {
            val read = input.read(header, total, header.size - total)
            if (read < 0) {
                if (total == 0) return 0
                throw IOException("Truncated tar header")
            }
            total += read
        }
        return total
    }

    private fun verifyChecksum(header: ByteArray) {
        val stored = parseNumber(header, 148, 8)
        var sum = 0L
        for (index in header.indices) {
            val value = if (index in 148..155) 32 else (header[index].toInt() and 0xff)
            sum += value
        }
        if (stored != sum) throw IOException("Invalid tar header checksum")
    }

    private fun parseNumber(block: ByteArray, offset: Int, length: Int): Long {
        val first = block[offset].toInt() and 0xff
        if (first and 0x80 != 0) throw IOException("Unsupported binary tar header field")
        var value = 0L
        var sawDigit = false
        for (index in 0 until length) {
            val byte = block[offset + index].toInt() and 0xff
            if (byte == 0 || byte == ' '.code) {
                if (sawDigit) break
                continue
            }
            if (byte < '0'.code || byte > '7'.code) {
                throw IOException("Invalid tar header number")
            }
            value = value * 8L + (byte - '0'.code)
            sawDigit = true
        }
        return value
    }

    private fun readString(block: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = offset + length
        while (end < limit && block[end].toInt() != 0) end++
        return String(block, offset, end - offset, Charsets.UTF_8)
    }

    companion object {
        private const val MAX_METADATA_BYTES = 1L shl 20
    }
}
