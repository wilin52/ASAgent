package com.wilin.asagent

import androidx.core.content.edit
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class Preferences(
    val enabled: Boolean = true,
    val mode: TravelMode? = null,
    val places: Map<String, String> = emptyMap()
)

// Only explicit settings edits are persisted. No model output is a write command.
internal class AgentMemory(context: Context) {
    private val store = context.getSharedPreferences("agent_memory", Context.MODE_PRIVATE)
    private val current = MutableStateFlow(Preferences(
        enabled = store.getBoolean("enabled", true),
        mode = TravelMode.entries.find { it.name == store.getString("mode", null) },
        places = store.all.entries.mapNotNull { (key, value) ->
            if (key.startsWith("place.") && value is String) key.removePrefix("place.") to value else null
        }.toMap()
    ))
    val state = current.asStateFlow()

    fun save(value: Preferences) {
        require(value.places.all { (name, place) ->
            name.isNotBlank() && name.length <= 24 && place.isNotBlank() && place.length <= 128
        })
        store.edit {
            clear()
            putBoolean("enabled", value.enabled)
            putString("mode", value.mode?.name)
            value.places.forEach { (name, place) -> putString("place.$name", place) }
        }
        current.value = value
    }
}
