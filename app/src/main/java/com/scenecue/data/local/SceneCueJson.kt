package com.scenecue.data.local

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json

/**
 * Single serialization configuration for persisted files and wire payloads.
 * Keep schemaVersion checks at the repository boundary; do not silently drop unknown enums.
 */
@OptIn(ExperimentalSerializationApi::class)
val SceneCueJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}
