package com.nuvio.tv.core.account

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AioAccountModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Test
    fun `decodes redeem response with url and github_js addons and appearance_v2`() {
        val raw = """
            {
              "token": "tok_abc123",
              "account": {
                "id": "acc_1",
                "code": "AIO-8899",
                "label": "Phong khach",
                "status": "active",
                "expires_at": null,
                "updated_at": 1700000000000
              },
              "addons": {
                "version": 3,
                "admin_override_at": 1700000001000,
                "items": [
                  {
                    "type": "url",
                    "url": "https://example.com/manifest.json",
                    "name": "Example",
                    "enabled": true,
                    "sort_order": 0
                  },
                  {
                    "type": "github_js",
                    "addon_id": "sample-vi",
                    "script_url": "https://raw.githubusercontent.com/user/repo/main/sample.js",
                    "repo_url": "https://github.com/user/repo",
                    "name": "Sample VI",
                    "enabled": false,
                    "sort_order": 1
                  }
                ]
              },
              "settings": {
                "version": 2,
                "admin_override_at": 1700000002000,
                "data": {
                  "features": {
                    "appearance_v2": {
                      "glass_transparency_percent": {"type": "int", "value": 50}
                    }
                  }
                }
              },
              "home_catalog": {
                "version": 1,
                "admin_override_at": 0,
                "data": {}
              },
              "cursors": {
                "watch_progress": 12,
                "watched": 4,
                "library": 7
              }
            }
        """.trimIndent()

        val decoded = json.decodeFromString<AioRedeemResponse>(raw)
        assertEquals("tok_abc123", decoded.token)
        assertEquals("AIO-8899", decoded.account.code)
        assertNull(decoded.account.expiresAt)
        assertEquals(2, decoded.addons.items.size)
        assertEquals("url", decoded.addons.items[0].type)
        assertEquals("github_js", decoded.addons.items[1].type)
        assertEquals("sample-vi", decoded.addons.items[1].addonId)
        assertEquals(false, decoded.addons.items[1].enabled)
        assertEquals(12L, decoded.cursors.watchProgress)
        assertEquals(4L, decoded.cursors.watched)
        assertEquals(7L, decoded.cursors.library)
        assertTrue(decoded.settings.data.containsKey("features"))
    }

    @Test
    fun `decodes delta response events cleanly`() {
        val raw = """
            {
              "mode": "delta",
              "cursor": 15,
              "has_more": false,
              "events": [
                {
                  "event_id": 15,
                  "content_key": "tt1234",
                  "op": "upsert",
                  "payload": {"content_id": "tt1234", "position": 12000},
                  "created_at": 1700000003000
                }
              ]
            }
        """.trimIndent()

        val decoded = json.decodeFromString<AioDeltaResponse>(raw)
        assertEquals("delta", decoded.mode)
        assertEquals(15L, decoded.cursor)
        assertEquals(1, decoded.events.size)
        assertEquals("tt1234", decoded.events[0].contentKey)
        assertEquals("tt1234", decoded.events[0].payload?.get("content_id")?.jsonPrimitive?.content)
    }
}
