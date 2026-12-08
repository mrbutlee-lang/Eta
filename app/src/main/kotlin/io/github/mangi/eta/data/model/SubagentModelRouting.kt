package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

@Serializable
internal data class SubagentModelRouting(
    val groups: List<SubagentModelGroup> = emptyList(),
    val manualGroupId: String? = null,
    val automatic: Boolean = false,
    val allowedGroupIds: List<String> = emptyList(),
    val maxConcurrent: Int = 3,
    val maxAttempts: Int = 3,
    val allowCrossProvider: Boolean = false,
    val aiMayReorder: Boolean = false,
)

@Serializable
internal data class SubagentModelGroup(
    val id: String,
    val name: String,
    val modelIds: List<String>,
)

internal val SubagentModelRouting.isRoutingActive: Boolean
    get() = automatic || manualGroupId != null

internal fun SubagentModelRouting.selectableGroups(): List<SubagentModelGroup> =
    if (automatic) groups.filter { it.id in allowedGroupIds }
    else groups.filter { it.id == manualGroupId }

/** Resolve requested preferences exclusively within the user-selected groups. */
internal fun SubagentModelRouting.orderedModelIds(
    requestedGroupId: String? = null,
    preferredModelId: String? = null,
): List<String> {
    val authorizedGroups = selectableGroups()
    val candidates = if (requestedGroupId != null) {
        require(automatic) { "Group selection requires automatic routing" }
        listOf(requireNotNull(authorizedGroups.firstOrNull { it.id == requestedGroupId }) {
            "The requested model group is not authorized"
        })
    } else {
        authorizedGroups
    }.flatMap { it.modelIds }.distinct()

    if (preferredModelId == null) return candidates
    require(aiMayReorder && preferredModelId in candidates) { "The preferred model is not authorized" }
    return listOf(preferredModelId) + candidates.filterNot { it == preferredModelId }
}
