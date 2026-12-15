package com.sfedu.securenotes.crypto.internal

import java.util.UUID

internal const val UUID_SIZE_BYTES: Int = 16

/**
 * Encodes [uuid] as 16 big-endian bytes (`mostSignificantBits` followed by `leastSignificantBits`).
 */
internal fun uuidToBigEndianBytes(uuid: UUID): ByteArray {
    val bytes = ByteArray(UUID_SIZE_BYTES)
    writeUuidBigEndian(uuid, bytes, offset = 0)
    return bytes
}

/**
 * Writes [uuid] as 16 big-endian bytes into [destination] starting at [offset].
 */
internal fun writeUuidBigEndian(uuid: UUID, destination: ByteArray, offset: Int) {
    require(offset >= 0 && offset <= destination.size - UUID_SIZE_BYTES) {
        "Insufficient space for 16-byte UUID at offset $offset in array of size ${destination.size}"
    }
    writeLongBigEndian(uuid.mostSignificantBits, destination, offset)
    writeLongBigEndian(uuid.leastSignificantBits, destination, offset + Long.SIZE_BYTES)
}

private fun writeLongBigEndian(value: Long, destination: ByteArray, offset: Int) {
    for (index in 0 until Long.SIZE_BYTES) {
        val shift = (Long.SIZE_BYTES - 1 - index) * Byte.SIZE_BITS
        destination[offset + index] = ((value ushr shift) and 0xFFL).toByte()
    }
}
