package io.github.vibhor1102.macrion.feature.backup.data

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap

/** Issues belong to one scenario, including issues inherited from its historical conversion. */
internal class BackupScenarioAudit(private val scenarioName: String) {
    private val issues = mutableListOf<ImportIssue>()

    fun issue(item: String, kind: ImportIssueKind, detail: String) {
        issues += ImportIssue(scenarioName, item, kind, detail)
    }

    fun recordIssues(newIssues: List<ImportIssue>) {
        issues += newIssues
    }

    fun result(content: NormalizedBackupContent?): NormalizedScenario {
        if (content == null && issues.none { it.kind == ImportIssueKind.SCENARIO }) {
            issue("", ImportIssueKind.SCENARIO, "")
        }
        return NormalizedScenario(content?.json, issues.toList(), scenarioName, content?.conditionImageNames.orEmpty())
    }

    fun fields(value: JsonObject, allowed: Set<String>, item: String, kind: ImportIssueKind): Boolean {
        val unknown = value.keys - allowed
        unknown.forEach { issue(item, kind, it) }
        return unknown.isEmpty()
    }
    fun audit(value: JsonElement, descriptor: SerialDescriptor, item: String, kind: ImportIssueKind): Boolean {
        val unknown = unknownFields(value, descriptor)
        unknown.forEach { issue(item, kind, it) }
        return unknown.isEmpty()
    }
}

internal fun requireUniqueIds(ids: List<Long>) {
    require(ids.size == ids.toSet().size) { "duplicate identifiers" }
}

private val cachedEnumNames = ConcurrentHashMap<SerialDescriptor, Set<String>>()

private fun enumNamesFor(descriptor: SerialDescriptor): Set<String> =
    cachedEnumNames.getOrPut(descriptor) {
        buildSet(descriptor.elementsCount) {
            for (i in 0 until descriptor.elementsCount) add(descriptor.getElementName(i))
        }
    }

/** Unknown keys and enum values are reported at their owning behavioral component, never defaulted. */
@OptIn(ExperimentalSerializationApi::class)
private fun unknownFields(value: JsonElement, descriptor: SerialDescriptor, path: String = ""): List<String> {
    if (value == JsonNull) return emptyList()
    return when (descriptor.kind) {
        SerialKind.ENUM -> if ((value as? JsonPrimitive)?.content in enumNamesFor(descriptor)) emptyList() else listOf("$path=${value.toString().take(80)}")
        StructureKind.LIST -> if (value is JsonArray) value.flatMapIndexed { index, child -> unknownFields(child, descriptor.getElementDescriptor(0), "$path[$index]") } else listOf(path)
        StructureKind.CLASS, StructureKind.OBJECT -> if (value is JsonObject) value.flatMap { (key, child) ->
            val index = descriptor.getElementIndex(key)
            val name = if (path.isEmpty()) key else "$path.$key"
            if (index == kotlinx.serialization.encoding.CompositeDecoder.UNKNOWN_NAME) listOf(name) else unknownFields(child, descriptor.getElementDescriptor(index), name)
        } else listOf(path)
        is PrimitiveKind -> {
            val primitive = value as? JsonPrimitive
            val valid = primitive != null && when (descriptor.kind) {
                PrimitiveKind.STRING -> primitive.isString
                PrimitiveKind.CHAR -> primitive.isString && primitive.content.length == 1
                PrimitiveKind.BOOLEAN -> !primitive.isString && primitive.booleanOrNull != null
                PrimitiveKind.BYTE -> !primitive.isString && primitive.intOrNull?.let { it in Byte.MIN_VALUE..Byte.MAX_VALUE } == true
                PrimitiveKind.SHORT -> !primitive.isString && primitive.intOrNull?.let { it in Short.MIN_VALUE..Short.MAX_VALUE } == true
                PrimitiveKind.INT -> !primitive.isString && primitive.intOrNull != null
                PrimitiveKind.LONG -> !primitive.isString && primitive.longOrNull != null
                PrimitiveKind.FLOAT -> !primitive.isString && primitive.floatOrNull?.isFinite() == true
                PrimitiveKind.DOUBLE -> !primitive.isString && primitive.doubleOrNull?.isFinite() == true
                else -> false
            }
            if (valid) emptyList() else listOf(path)
        }
        else -> emptyList()
    }
}
