package com.stillnote.shared

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.longOrNull

/**
 * Strict validation shared by the notes file, JSON backups, the trash file and the draft file.
 * The note fields and their JSON types are the existing on-disk/backup format and must not change.
 */
internal object NoteJson {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun parseNoteArray(content: String): List<Note> {
        val array = json.parseToJsonElement(content) as? JsonArray
            ?: throw IllegalArgumentException("Expected a note array")
        return array.map(::parseNote)
    }

    fun parseNote(element: JsonElement): Note {
        val item = element as? JsonObject ?: throw IllegalArgumentException("Expected a note object")
        for (key in listOf("id", "title", "body")) {
            requireString(item, key)
        }
        for (key in listOf("createdAt", "updatedAt")) {
            requireTimestamp(item, key)
        }
        item["pinned"]?.let {
            require(it is JsonPrimitive && !it.isString && it.booleanOrNull != null) { "Expected a Boolean for pinned" }
        }
        return json.decodeFromJsonElement<Note>(item)
    }

    fun requireString(item: JsonObject, key: String): String {
        val value = item[key] as? JsonPrimitive
        require(value?.isString == true) { "Expected a string for $key" }
        return value.content
    }

    fun requireTimestamp(item: JsonObject, key: String): Long {
        val value = item[key] as? JsonPrimitive
        val number = value?.takeIf { !it.isString }?.longOrNull
        require(number != null) { "Expected an epoch timestamp for $key" }
        return number
    }

    fun requireObject(element: JsonElement?, what: String): JsonObject =
        element as? JsonObject ?: throw IllegalArgumentException("Expected $what object")

    fun requireArray(element: JsonElement?, what: String): JsonArray =
        element as? JsonArray ?: throw IllegalArgumentException("Expected $what array")

    /** Files written by this app carry {"version": 1}; a newer version is never overwritten blindly. */
    fun requireSupportedVersion(item: JsonObject, supported: Int) {
        val version = (item["version"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        require(version != null && version in 1..supported.toLong()) { "Unsupported file version" }
    }
}
