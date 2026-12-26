package com.elasticninja.trainer.data

import kotlinx.serialization.json.Json

/** Shared JSON configuration for storage and import. */
val AppJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}
