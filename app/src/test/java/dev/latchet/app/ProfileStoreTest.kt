package dev.latchet.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProfileStoreTest {
    private class MemoryStore : KeyValueStore {
        private val data = linkedMapOf<String, Any>()

        override fun getString(key: String, default: String?): String? = data[key] as? String ?: default
        override fun getBoolean(key: String, default: Boolean): Boolean = data[key] as? Boolean ?: default
        override fun keys(): Set<String> = data.keys.toSet()

        override fun edit(block: KeyValueEditor.() -> Unit) {
            object : KeyValueEditor {
                override fun putString(key: String, value: String?) {
                    if (value == null) data.remove(key) else data[key] = value
                }

                override fun putBoolean(key: String, value: Boolean) {
                    data[key] = value
                }

                override fun remove(key: String) {
                    data.remove(key)
                }
            }.block()
        }
    }

    @Test fun profileIdValidationRejectsTraversalAndBadCharacters() {
        assertTrue(validProfileId("default"))
        assertTrue(validProfileId("work_1-eu"))
        assertTrue(validProfileId("a".repeat(32)))

        assertFalse(validProfileId(""))
        assertFalse(validProfileId("a".repeat(33)))
        assertFalse(validProfileId("Work"))
        assertFalse(validProfileId("../escape"))
        assertFalse(validProfileId("a/b"))
        assertFalse(validProfileId("a.b"))
        assertFalse(validProfileId("has space"))
    }

    @Test fun legacyMigrationPreservesNodeFilesAndMetadataWithZeroLoss() {
        val root = Files.createTempDirectory("latchet-android-migrate").toFile()
        try {
            val legacyDir = File(root, LEGACY_NODE_DIR_NAME).apply { mkdirs() }
            File(legacyDir, "node.key").writeText("secret-key")
            File(legacyDir, "state.json").writeText("""{"node":"n1"}""")

            val legacyPrefs = MemoryStore().apply {
                edit {
                    putString("name", "pixel-9")
                    putString("displayName", "Studio")
                    putString("suffix", "studio.latchet.internal")
                    putBoolean("exit", true)
                    putBoolean("autostart", true)
                }
            }
            val profilePrefs = MemoryStore()
            val store = ProfileStore(profilePrefs, legacyPrefs, root)

            assertTrue(store.migrateLegacyIfNeeded())
            assertFalse("second migration is a no-op", store.migrateLegacyIfNeeded())

            val migratedDir = profileDir(root, DEFAULT_PROFILE_ID)
            assertFalse(legacyDir.exists())
            assertEquals("secret-key", File(migratedDir, "node.key").readText())
            assertEquals("""{"node":"n1"}""", File(migratedDir, "state.json").readText())

            val active = store.activeProfile()
            assertNotNull(active)
            assertEquals(DEFAULT_PROFILE_ID, active?.id)
            assertEquals("pixel-9", active?.name)
            assertEquals("Studio", active?.displayName)
            assertEquals("studio.latchet.internal", active?.suffix)
            assertEquals(true, active?.exit)
            assertEquals(true, active?.autostart)
            assertTrue("legacy prefs cleared after migration", legacyPrefs.keys().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun multipleProfilesSwitchUpdateAndDeleteFallbackCleanly() {
        val root = Files.createTempDirectory("latchet-android-multi").toFile()
        try {
            val store = ProfileStore(MemoryStore(), MemoryStore(), root)

            val workId = store.generateProfileId("Work VPN")
            assertEquals("work-vpn", workId)
            profileDir(root, workId).apply { mkdirs(); File(this, "node.key").writeText("work-key") }
            store.upsert(Profile(id = workId, name = "pixel-work", displayName = "Work VPN"), makeActive = true)

            val homeId = store.generateProfileId("Work VPN")
            assertEquals("work-vpn-2", homeId)
            profileDir(root, homeId).apply { mkdirs(); File(this, "node.key").writeText("home-key") }
            store.upsert(Profile(id = homeId, name = "pixel-home", displayName = "Home", autostart = true), makeActive = false)

            assertEquals(workId, store.activeProfile()?.id)
            assertEquals(2, store.state().profiles.size)

            // Per-profile settings stay isolated.
            store.updateExit(workId, true)
            assertEquals(true, store.get(workId)?.exit)
            assertEquals(false, store.get(homeId)?.exit)
            assertEquals(false, store.get(workId)?.autostart)
            assertEquals(true, store.get(homeId)?.autostart)

            // Switching active profile works and refuses unknown IDs.
            assertFalse(store.setActive("unknown"))
            assertTrue(store.setActive(homeId))
            assertEquals(homeId, store.activeProfile()?.id)

            // Deleting the active profile falls back to the remaining profile without deleting its files.
            assertTrue(store.deleteProfile(homeId))
            assertFalse(profileDir(root, homeId).exists())
            assertTrue(File(profileDir(root, workId), "node.key").exists())
            assertEquals(workId, store.activeProfile()?.id)

            // Deleting the last profile leaves registry empty.
            assertTrue(store.deleteProfile(workId))
            assertNull(store.activeProfile())
            assertTrue(store.state().profiles.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }
}
