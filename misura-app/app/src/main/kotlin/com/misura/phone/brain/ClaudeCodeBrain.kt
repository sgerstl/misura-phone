package com.misura.phone.brain

import com.misura.core.agent.*
import kotlinx.serialization.json.*

/** The user's own Claude Code, reached through claude-code-bridge on this phone. Misura never holds the Claude login;
 *  [token] is only the bridge's pairing token. Spike: see claude-code-bridge/README.md. */
internal const val CLAUDE_CODE_BRIDGE = "http://127.0.0.1:8766"

internal class ClaudeCodeBrain(private val token: String, private val model: String, private val role: String,
    private val readTimeoutMs: Int = 60_000, baseUrl: String = CLAUDE_CODE_BRIDGE) : Brain {
    private val url = fixedOrigin(baseUrl, CLAUDE_CODE_BRIDGE) + "/next"
    private val state = ProviderTurns("claude_code", model)

    override suspend fun next(system: String, turns: List<Turn>, tools: List<ToolSpec>): BrainReply {
        val body = buildJsonObject {
            put("model", model); put("role", role); put("system", system)
            putJsonArray("tools") { tools.forEach { add(buildJsonObject {
                put("name", it.name); put("description", it.description); put("input_schema", nativeSchema(it.parameters))
            }) } }
            putJsonArray("messages") {
                for (t in providerHistory(turns)) add(buildJsonObject {
                    put("role", t.role)
                    putJsonArray("parts") {
                        for (part in t.content.array("parts")) {
                            val p = part.objectValue()
                            add(when {
                                "text" in p -> buildJsonObject { put("text", p.string("text")) }
                                "functionCall" in p -> { val f = p.getValue("functionCall").objectValue()
                                    buildJsonObject { putJsonObject("call") { put("id", f.string("id")); put("name", f.string("name")); put("args", f.getValue("args")) } } }
                                else -> { val r = p.getValue("functionResponse").objectValue()
                                    buildJsonObject { putJsonObject("result") { put("id", r.string("id")); put("name", r.string("name")); put("response", r.getValue("response")) } } }
                            })
                        }
                    }
                })
            }
        }
        return nativePost(url, mapOf("Authorization" to "Bearer $token"), body, readTimeoutMs) { root, bytes, ms ->
            val raw = root.array("parts")
            val parts = raw.map {
                val p = it.objectValue()
                when {
                    "text" in p -> visibleText(p.string("text"))
                    "call" in p -> { val c = p.getValue("call").objectValue(); callPart(c.string("id"), c.string("name"), c["args"]?.objectValue() ?: bad()) }
                    else -> bad()
                }
            }
            val u = root["usage"] as? JsonObject
            state.reply(parts, raw, Usage(u?.count("input_tokens") ?: 0, u?.count("output_tokens") ?: 0, 0, u?.count("cache_read_input_tokens") ?: 0, bytes, ms))
        }
    }
}
