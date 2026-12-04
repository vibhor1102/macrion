package io.github.vibhor1102.macrion.core.base.gesture

import androidx.room.TypeConverter
import kotlinx.serialization.json.Json

/** Room stores one small path value; native backup serializes [SwipePath] as readable JSON. */
class SwipePathRoomConverter {
    @TypeConverter
    fun fromColumn(value: String?): SwipePath? = value?.let { Json.decodeFromString<SwipePath>(it) }

    @TypeConverter
    fun toColumn(value: SwipePath?): String? = value?.let { Json.encodeToString(it) }
}
