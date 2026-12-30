package com.wilin.asagent

import android.content.Context
import org.json.JSONObject
import java.security.MessageDigest

internal fun ByteArray.hexDigest() = joinToString("") { "%02x".format(it) }

internal data class EvaluationCase(val id: String, val input: String, val expected: AgentIntent)

internal data class EvaluationDataset(
    val version: String, val protocol: String, val cases: List<EvaluationCase>
) {
    companion object {
        fun load(context: Context, personal: List<EvaluationCase> = emptyList()): EvaluationDataset {
            val bytes = context.assets.open("evaluation.json").use { it.readBytes() }
            val root = JSONObject(bytes.toString(Charsets.UTF_8))
            val version = root.getString("version")
            val rows = root.getJSONArray("cases")
            val cases = List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val id = row.getString("id")
                val input = row.getString("input")
                val expected = AgentIntentParser.fromModel(row.getJSONObject("expected").toString())
                require(id.isNotBlank() && input.isNotBlank() && expected !is AgentIntent.Invalid)
                EvaluationCase(id, input, expected)
            }
            require(version.isNotBlank() && cases.isNotEmpty() && cases.distinctBy { it.id }.size == cases.size)
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(bytes)
            digest.update(LocalModelRuntime.SYSTEM_PROMPT.toByteArray())
            // Bump the scoring protocol when decoding, generation or scoring changes.
            digest.update("normalized-v1/no_think/96/isolated".toByteArray())
            val additions = personal.sortedBy { it.id }
            val labeledInputs = additions.map { it.input }.toSet()
            val merged = cases.filterNot { it.input in labeledInputs } + additions
            require(merged.distinctBy { it.id }.size == merged.size)
            additions.forEach {
                val record = org.json.JSONArray().put(it.id).put(it.input).put(it.expected.labelJson())
                digest.update(record.toString().toByteArray())
            }
            val suffix = if (additions.isEmpty()) "" else " · 个人 ${additions.size}"
            return EvaluationDataset(version + suffix, digest.digest().hexDigest(), merged)
        }
    }
}
