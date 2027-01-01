package com.elasticninja.trainer.upload

import com.elasticninja.trainer.account.AuthApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The 200 body of `POST /v1/results` (docs/backend-api.md section 4). Unknown fields are ignored; the three lists
 * must be present with the documented types, else [parse] returns null and the batch counts as a retryable failure.
 */
data class ResultsReply(
    val accepted: List<String>,
    val duplicate: List<String>,
    val rejected: List<Rejection>,
) {
    data class Rejection(val resultId: String, val reason: String)

    companion object {
        /** The server's code when an account is being deleted or was deleted (section 6). */
        const val ACCOUNT_GONE = "account_gone"
        /** A reply this large is not one the contract produces for 50 results. */
        const val MAX_BODY_CHARS = 1024 * 1024

        fun parse(body: String?): ResultsReply? {
            val obj = parseObject(body) ?: return null
            val accepted = strings(obj["accepted"]) ?: return null
            val duplicate = strings(obj["duplicate"]) ?: return null
            val rejectedArray = obj["rejected"] as? JsonArray ?: return null
            val rejected = rejectedArray.map { e ->
                val r = e as? JsonObject ?: return null
                Rejection(string(r["resultId"]) ?: return null, string(r["reason"]) ?: return null)
            }
            return ResultsReply(accepted, duplicate, rejected)
        }

        /** The `error` code of an error body (`{ "error": "code", ... }`), or null when the body has none. */
        fun errorCode(body: String?): String? = parseObject(body)?.let { string(it["error"]) }

        /** The CDN's per-address limit (a 403 with no JSON `error` code): handled as a 429 with no Retry-After (ET-99). */
        fun cdnLimited(status: Int, body: String?): Boolean = AuthApi.cdnLimited(status, errorCode(body))

        private fun parseObject(body: String?): JsonObject? {
            if (body.isNullOrBlank() || body.length > MAX_BODY_CHARS) return null
            return try {
                Json.parseToJsonElement(body) as? JsonObject
            } catch (e: IllegalArgumentException) { // SerializationException is one.
                null
            } catch (e: StackOverflowError) {
                null
            }
        }

        private fun string(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun strings(e: JsonElement?): List<String>? {
            val array = e as? JsonArray ?: return null
            return array.map { string(it) ?: return null }
        }
    }
}
