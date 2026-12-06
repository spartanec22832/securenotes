package com.sfedu.securenotes.core.database

import androidx.room.TypeConverter
import java.util.UUID

/**
 * Room type converters storing [UUID] values strictly as canonical strings (`TEXT`).
 */
class RoomConverters {
    @TypeConverter
    fun fromUuid(uuid: UUID?): String? = uuid?.toString()

    @TypeConverter
    fun toUuid(value: String?): UUID? = value?.let(UUID::fromString)
}
