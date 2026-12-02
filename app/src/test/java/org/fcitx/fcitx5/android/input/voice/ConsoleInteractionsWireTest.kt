/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM smokes for the Google Interactions wire: the request the backend would
 * send and the SSE text stream, both handled by the same pure functions
 * production uses.
 */
class ConsoleInteractionsWireTest {

    private fun resolved(overlay: JsonObject = JsonObject(emptyMap())) = ConsoleCatalog.Resolved(
        model = "gemini-3.8-flash",
        protocol = ConsoleApi.INTERACTIONS_PROTOCOL,
        baseUrl = "https://opencode.ai/inference/google/v1beta",
        headers = emptyMap(),
        bodyOverlay = overlay,
    )

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.scalar(key: String): String? =
        (this[key] as? JsonPrimitive)?.content

    private fun JsonObject.boolean(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()

    private fun sse(vararg events: String): String = events.joinToString("\n\n") + "\n\n"

    @Test
    fun interactionsRequestUsesFixedPathAndSnakeCaseBody() {
        val overlay = buildJsonObject {
            put("generation_config", buildJsonObject {
                put("thinking_level", "high")
                put("thinking_summaries", "auto")
                put("totally-unknown", "x")
            })
            put("temperature", 0.2)
            put("topP", 0.7)
            put("max_output_tokens", 512)
            // Protected and unknown keys must never reach the wire.
            put("model", "evil")
            put("input", buildJsonArray {})
            put("stream", false)
            put("store", true)
            put("system_instruction", "evil")
            put("safety_settings", buildJsonArray {})
            put("totally-unknown", "x")
        }
        val resolved = resolved(overlay)

        // The model rides in the body only; the path never embeds it.
        assertEquals(
            "https://opencode.ai/inference/google/v1beta/interactions",
            ConsoleBackend.requestUrl(resolved),
        )

        val body = ConsoleBackend.buildInteractionsBody(
            resolved,
            audioBase64 = "QUJD",
            prompt = "take a note",
            selectedText = null,
            imageBase64 = "data:image/JPEG;base64,Zm9v",
        )
        assertEquals("gemini-3.8-flash", body.string("model"))
        assertEquals(true, body.boolean("stream"))
        assertEquals(false, body.boolean("store"))
        assertEquals(ConsoleBackend.TRANSCRIPTION_SYSTEM_PROMPT, body.string("system_instruction"))

        val input = body["input"]!!.jsonArray[0].jsonObject
        assertEquals("user_input", input.string("type"))
        val content = input["content"]!!.jsonArray
        // Context, screenshot, audio markers, WAV, reminder.
        assertEquals(6, content.size)
        assertEquals(
            "<TRANSCRIPTION_CONTEXT>\ntake a note\n</TRANSCRIPTION_CONTEXT>",
            content[0].jsonObject.string("text"),
        )
        val image = content[1].jsonObject
        assertEquals("image", image.string("type"))
        assertEquals("Zm9v", image.string("data"))
        // The MIME type is normalized to lower case on this wire.
        assertEquals("image/jpeg", image.string("mime_type"))
        assertEquals("<audio-starts>", content[2].jsonObject.string("text"))
        val audio = content[3].jsonObject
        assertEquals("audio", audio.string("type"))
        assertEquals("QUJD", audio.string("data"))
        assertEquals("audio/wav", audio.string("mime_type"))
        assertEquals("<audio-ends>", content[4].jsonObject.string("text"))
        assertEquals(
            "<system-reminder>\n${ConsoleBackend.TRANSCRIPTION_INSTRUCTION}\n</system-reminder>",
            content[5].jsonObject.string("text"),
        )

        val safety = body["safety_settings"]!!.jsonArray
        assertEquals(4, safety.size)
        assertEquals(
            listOf("harassment", "hate_speech", "sexually_explicit", "dangerous_content"),
            safety.map { it.jsonObject.string("type") },
        )
        assertTrue(safety.all { it.jsonObject.string("threshold") == "off" })

        // The variant and flat overlay keys land in the snake_case object.
        val generationConfig = body["generation_config"]!!.jsonObject
        assertEquals("high", generationConfig.string("thinking_level"))
        assertEquals("auto", generationConfig.string("thinking_summaries"))
        assertEquals("0.2", generationConfig.scalar("temperature"))
        assertEquals("0.7", generationConfig.scalar("top_p"))
        assertEquals("512", generationConfig.scalar("max_output_tokens"))
        assertNull(generationConfig["totally-unknown"])

        // Protected overlay keys lost to the request's own values.
        assertEquals("gemini-3.8-flash", body.string("model"))
        assertEquals(true, body.boolean("stream"))
        assertEquals(false, body.boolean("store"))
        assertEquals(ConsoleBackend.TRANSCRIPTION_SYSTEM_PROMPT, body.string("system_instruction"))
        assertEquals(4, body["safety_settings"]!!.jsonArray.size)
        assertNull(body["totally-unknown"])
        assertNull(body["previous_interaction_id"])
        assertNull(body["tools"])
        assertNull(body["background"])
        assertNull(body["response_format"])
        assertNull(body["service_tier"])
    }

    @Test
    fun interactionsStreamKeepsThoughtsOutAndRequiresTerminalSuccess() {
        val stream = listOf(
            """data: {"event_type":"interaction.created","interaction":{"id":"int_1"}}""",
            """data: {"event_type":"step.start","index":0,"step":{"type":"thought"}}""",
            """data: {"event_type":"step.delta","index":0,"delta":{"type":"thought_summary","content":{"type":"text","text":"thinking"}}}""",
            """data: {"event_type":"step.delta","index":0,"delta":{"type":"thought_signature","signature":"sig"}}""",
            """data: {"event_type":"step.start","index":1,"step":{"type":"model_output"}}""",
            """data: {"event_type":"step.delta","index":1,"delta":{"type":"text","text":"hel"}}""",
            """data: {"event_type":"step.delta","index":1,"delta":{"type":"text","text":"lo"}}""",
            """data: {"event_type":"step.delta","index":1,"delta":{"type":"text_annotation_delta"}}""",
            """data: {"event_type":"step.start","index":2,"step":{"type":"function_call","id":"call_1","name":"noop"}}""",
            """data: {"event_type":"step.delta","index":2,"delta":{"type":"arguments_delta","arguments":"{}"}}""",
            """data: {"event_type":"interaction.completed","interaction":{"status":"completed"}}""",
            "data: [DONE]",
        )
        assertEquals("hello", ConsoleBackend.parseInteractionsStream(sse(*stream.toTypedArray())).text)

        // [DONE] alone is not success, and neither is EOF after partial text.
        assertInteractionsFailure("data: [DONE]\n\n")
        assertInteractionsFailure(
            sse(
                """data: {"event_type":"step.start","index":0,"step":{"type":"model_output"}}""",
                """data: {"event_type":"step.delta","index":0,"delta":{"type":"text","text":"half"}}""",
                "data: [DONE]",
            )
        )
        // A continued interaction is not a finished transcription.
        assertInteractionsFailure(
            sse(
                """data: {"event_type":"interaction.completed","interaction":{"status":"requires_continuation"}}"""
            )
        )
        // A content-filter code reuses the shared provider-filter message.
        val filtered = assertInteractionsFailure(
            sse("""data: {"event_type":"error","error":{"code":"SAFETY","message":"blocked"}}""")
        )
        assertTrue(filtered.message!!.contains("content filter"))
        // A bare string error fails too.
        assertInteractionsFailure(sse("""data: {"event_type":"error","error":"boom"}"""))
        // A failed interaction surfaces its own messages.
        val failed = assertInteractionsFailure(
            sse(
                """data: {"event_type":"interaction.completed","interaction":{"status":"failed","errors":[{"message":"upstream failed"}]}}"""
            )
        )
        assertTrue(failed.message!!.contains("upstream failed"))
    }

    private fun assertInteractionsFailure(stream: String): TranscriptionException =
        assertThrows(TranscriptionException::class.java) {
            ConsoleBackend.parseInteractionsStream(stream)
        }
}
