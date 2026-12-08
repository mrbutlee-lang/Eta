package io.github.mangi.eta.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentModelRoutingTest {
    private val coding = SubagentModelGroup("coding", "Coding", listOf("fast", "deep"))
    private val research = SubagentModelGroup("research", "Research", listOf("search"))
    private val routing = SubagentModelRouting(
        groups = listOf(coding, research),
        automatic = true,
        allowedGroupIds = listOf(coding.id),
    )

    @Test fun automaticSelectionUsesOnlyAuthorizedGroups() {
        assertEquals(coding.modelIds, routing.orderedModelIds())
        assertThrows(IllegalArgumentException::class.java) { routing.orderedModelIds(research.id) }
        assertThrows(IllegalArgumentException::class.java) {
            routing.copy(aiMayReorder = true).orderedModelIds(preferredModelId = "search")
        }
    }

    @Test fun preferredModelRequiresPermissionAndBelongsToSelectedGroup() {
        assertThrows(IllegalArgumentException::class.java) { routing.orderedModelIds(coding.id, "deep") }
        val allowed = routing.copy(allowedGroupIds = listOf(coding.id, research.id), aiMayReorder = true)
        assertEquals(listOf("deep", "fast"), allowed.orderedModelIds(coding.id, "deep"))
        assertThrows(IllegalArgumentException::class.java) { allowed.orderedModelIds(coding.id, "search") }
    }

    @Test fun emptyAutomaticRangeRemainsActiveAndManualModePinsGroup() {
        val empty = routing.copy(allowedGroupIds = emptyList())
        assertTrue(empty.isRoutingActive)
        assertTrue(empty.orderedModelIds().isEmpty())
        val manual = routing.copy(automatic = false, manualGroupId = research.id)
        assertEquals(research.modelIds, manual.orderedModelIds())
        assertThrows(IllegalArgumentException::class.java) { manual.orderedModelIds(coding.id) }
        assertFalse(SubagentModelRouting().isRoutingActive)
    }
}
