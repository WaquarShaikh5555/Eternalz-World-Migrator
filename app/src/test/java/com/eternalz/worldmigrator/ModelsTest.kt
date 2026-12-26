package com.eternalz.worldmigrator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {
    @Test fun playerCountsAndPositionAreStructured() {
        val player = parsePlayer(mapOf("key" to "~local_player", "level" to 7L, "xp_progress" to 0.25,
            "position" to listOf(12.5, 64.0, -30.25), "counts" to mapOf("Inventory" to 2L, "Armor" to 1L),
            "items" to mapOf("Inventory" to listOf("0:diamond_sword x1")), "used" to true))
        assertEquals("Me · phone host", player.displayKey)
        assertEquals(3, player.totalItems)
        assertEquals("12.50, 64.00, -30.25", player.positionText)
        assertTrue(player.used)
        assertEquals("7 levels · 25.0% to next", player.xpText)
    }

    @Test fun planPreservesEveryStructuredChange() {
        val plan = parsePlan(mapOf("plan_id" to "abcdef123456", "record_count" to 4L,
            "players" to listOf(mapOf("source" to mapOf("key" to "local"), "target" to mapOf("key" to "player_server_x"),
                "result" to mapOf("key" to "player_server_x"), "copied" to listOf("Inventory"), "kept" to listOf("UniqueID"),
                "dropped" to listOf("Dead", "DeathTime"), "server_only" to listOf("GameType"),
                "changes" to listOf(mapOf("field" to "Dead", "before" to "1", "after" to "not present")))),
            "references" to listOf(mapOf("key" to "actorprefix1", "changes" to listOf(mapOf("field" to "OwnerNew", "before" to "-1", "after" to "-2")))),
            "warnings" to emptyList<String>()))
        assertEquals(4, plan.recordCount)
        assertEquals("Dead", plan.players.single().changes.single().field)
        assertEquals("-2", plan.references.single().changes.single().after)
        assertFalse(plan.players.single().dropped.isEmpty())
    }
}
