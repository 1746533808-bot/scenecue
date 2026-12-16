package com.scenecue.data.live

import com.scenecue.domain.live.LiveAnalysis
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

class LiveAnalysisParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Strict parser + validator for the LiveAnalysis protocol. Accepts raw JSON or a single
 * markdown code fence, then enforces protocol invariants before any result reaches the engine.
 */
object LiveAnalysisParser {

    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        isLenient = true
    }

    fun parse(raw: String): LiveAnalysis {
        val candidate = extractJsonObject(raw)
            ?: throw LiveAnalysisParseException("Response does not contain a JSON object")
        val analysis = try {
            json.decodeFromString(LiveAnalysis.serializer(), candidate)
        } catch (e: SerializationException) {
            throw LiveAnalysisParseException("Invalid LiveAnalysis JSON: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw LiveAnalysisParseException("Invalid LiveAnalysis JSON: ${e.message}", e)
        }
        validate(analysis)
        return analysis
    }

    fun validate(analysis: LiveAnalysis) {
        val version = analysis.schemaVersion.trim()
        if (version.isEmpty() || !version.startsWith("1.")) {
            throw LiveAnalysisParseException("Unsupported schemaVersion: '${analysis.schemaVersion}'")
        }
        if (analysis.sceneDescription.isBlank()) {
            throw LiveAnalysisParseException("sceneDescription must not be blank")
        }
        requireConfidence("confidence", analysis.confidence)
        if (analysis.currentFrameAnalysis.summary.isBlank()) {
            throw LiveAnalysisParseException("currentFrameAnalysis.summary must not be blank")
        }
        if (analysis.directorDecision.instruction.isBlank()) {
            throw LiveAnalysisParseException("directorDecision.instruction must not be blank")
        }
        analysis.shotGoalMatch.score?.let { requireConfidence("shotGoalMatch.score", it) }
        analysis.subjects.forEachIndexed { index, subject ->
            if (subject.label.isBlank()) {
                throw LiveAnalysisParseException("subjects[$index].label must not be blank")
            }
            subject.confidence?.let { requireConfidence("subjects[$index].confidence", it) }
            subject.approximateBox?.let { box ->
                val prefix = "subjects[$index].approximateBox"
                requireUnit(prefix, "left", box.left)
                requireUnit(prefix, "top", box.top)
                requireUnit(prefix, "right", box.right)
                requireUnit(prefix, "bottom", box.bottom)
                if (box.left >= box.right || box.top >= box.bottom) {
                    throw LiveAnalysisParseException("$prefix must have left < right and top < bottom")
                }
            }
        }
        analysis.spatialRelations.forEachIndexed { index, relation ->
            if (relation.relation.isBlank() || relation.description.isBlank()) {
                throw LiveAnalysisParseException("spatialRelations[$index] requires relation and description")
            }
            relation.confidence?.let { requireConfidence("spatialRelations[$index].confidence", it) }
        }
        analysis.anomalies.forEachIndexed { index, anomaly ->
            if (anomaly.code.isBlank()) {
                throw LiveAnalysisParseException("anomalies[$index].code must not be blank")
            }
        }
    }

    private fun requireConfidence(field: String, value: Float) {
        if (value.isNaN() || value < 0f || value > 1f) {
            throw LiveAnalysisParseException("$field must be within 0..1 but was $value")
        }
    }

    private fun requireUnit(prefix: String, field: String, value: Float) {
        if (value.isNaN() || value < 0f || value > 1f) {
            throw LiveAnalysisParseException("$prefix.$field must be within 0..1 but was $value")
        }
    }

    private fun extractJsonObject(raw: String): String? {
        var text = raw.trim()
        if (text.startsWith("```")) {
            val firstNewline = text.indexOf('\n')
            text = if (firstNewline >= 0) text.substring(firstNewline + 1) else ""
            val closing = text.lastIndexOf("```")
            if (closing >= 0) text = text.substring(0, closing)
            text = text.trim()
        }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return text.substring(start, end + 1)
    }
}
