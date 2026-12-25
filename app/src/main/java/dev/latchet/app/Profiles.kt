package dev.latchet.app

import android.content.Context
import android.content.SharedPreferences
import java.io.File

internal const val DEFAULT_PROFILE_ID = "default"
internal const val PROFILES_PREFS_NAME = "profiles"
internal const val LEGACY_PREFS_NAME = "network"
internal const val PROFILES_DIR_NAME = "profiles"
internal const val LEGACY_NODE_DIR_NAME = "node"

private val PROFILE_ID_REGEX = Regex("^[a-z0-9_-]{1,32}$")

internal fun validProfileId(id: String): Boolean = PROFILE_ID_REGEX.matches(id)

internal fun profileDir(noBackupFilesDir: File, id: String): File {
    require(validProfileId(id)) { "Invalid profile id: $id" }
    return File(File(noBackupFilesDir, PROFILES_DIR_NAME), id)
}

internal data class Profile(
    val id: String,
    val name: String = "",
    val displayName: String? = null,
    val suffix: String? = null,
    val exit: Boolean = false,
    val autostart: Boolean = false,
) {
    val label: String
        get() = listOf(displayName, suffix, name, id).firstOrNull { !it.isNullOrBlank() }.orEmpty()
}

internal data class ProfileRegistryState(
    val activeId: String? = null,
    val profiles: List<Profile> = emptyList(),
) {
    val active: Profile?
        get() = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
}

internal interface KeyValueStore {
    fun getString(key: String, default: String? = null): String?
    fun getBoolean(key: String, default: Boolean = false): Boolean
    fun keys(): Set<String>
    fun edit(block: KeyValueEditor.() -> Unit)
}

internal interface KeyValueEditor {
    fun putString(key: String, value: String?)
    fun putBoolean(key: String, value: Boolean)
    fun remove(key: String)
}

internal class SharedPreferencesKeyValueStore(
    private val prefs: SharedPreferences,
) : KeyValueStore {
    override fun getString(key: String, default: String?): String? = prefs.getString(key, default)

    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)

    override fun keys(): Set<String> = prefs.all.keys.toSet()

    override fun edit(block: KeyValueEditor.() -> Unit) {
        val editor = prefs.edit()
        object : KeyValueEditor {
            override fun putString(key: String, value: String?) {
                if (value == null) editor.remove(key) else editor.putString(key, value)
            }

            override fun putBoolean(key: String, value: Boolean) {
                editor.putBoolean(key, value)
            }

            override fun remove(key: String) {
                editor.remove(key)
            }
        }.block()
        editor.apply()
    }
}

/**
 * Manages named network profiles on disk (`noBackupFilesDir/profiles/<id>/`) and in preferences.
 *
 * Legacy single-profile installs (`noBackupFilesDir/node` and `SharedPreferences("network")`)
 * are automatically migrated into the `default` profile without losing credentials.
 */
internal class ProfileStore(
    private val store: KeyValueStore,
    private val legacyStore: KeyValueStore?,
    private val noBackupFilesDir: File,
) {
    fun migrateLegacyIfNeeded(): Boolean {
        val existingIds = readIds()
        if (existingIds.isNotEmpty()) return false

        val legacyDir = File(noBackupFilesDir, LEGACY_NODE_DIR_NAME)
        val legacyName = legacyStore?.getString("name", null).orEmpty()
        val hasLegacyPrefs = legacyName.isNotBlank()
        val hasLegacyDir = legacyDir.exists()
        if (!hasLegacyPrefs && !hasLegacyDir) return false

        val targetDir = profileDir(noBackupFilesDir, DEFAULT_PROFILE_ID)
        if (hasLegacyDir && !targetDir.exists()) {
            targetDir.parentFile?.mkdirs()
            if (!legacyDir.renameTo(targetDir)) {
                if (!legacyDir.copyRecursively(targetDir, overwrite = true)) return false
                legacyDir.deleteRecursively()
            }
        }

        val profile = Profile(
            id = DEFAULT_PROFILE_ID,
            name = legacyName,
            displayName = legacyStore?.getString("displayName", null),
            suffix = legacyStore?.getString("suffix", null),
            exit = legacyStore?.getBoolean("exit", false) ?: false,
            autostart = legacyStore?.getBoolean("autostart", false) ?: false,
        )
        upsert(profile, makeActive = true)

        // Clear legacy prefs only after the migrated profile is persisted.
        legacyStore?.let { legacy ->
            val legacyKeys = legacy.keys()
            if (legacyKeys.isNotEmpty()) {
                legacy.edit { legacyKeys.forEach(::remove) }
            }
        }
        return true
    }

    fun state(): ProfileRegistryState {
        val ids = readIds()
        val profiles = ids.map { readProfile(it) }
        val activeRaw = store.getString(KEY_ACTIVE, null)?.takeIf { validProfileId(it) }
        val activeId = when {
            activeRaw != null && ids.contains(activeRaw) -> activeRaw
            else -> ids.firstOrNull()
        }
        return ProfileRegistryState(activeId = activeId, profiles = profiles)
    }

    fun activeProfile(): Profile? = state().active

    fun get(id: String): Profile? {
        if (!validProfileId(id)) return null
        if (!readIds().contains(id)) return null
        return readProfile(id)
    }

    fun generateProfileId(hint: String?): String {
        val existing = readIds().toSet()
        val base = slugify(hint).ifEmpty { DEFAULT_PROFILE_ID }
        if (base !in existing && validProfileId(base)) return base
        var index = 2
        while (true) {
            val suffix = "-$index"
            val prefix = base.take(32 - suffix.length).trimEnd('-', '_').ifEmpty { "net" }
            val candidate = "$prefix$suffix"
            if (candidate !in existing && validProfileId(candidate)) return candidate
            index++
        }
    }

    fun upsert(profile: Profile, makeActive: Boolean = false) {
        require(validProfileId(profile.id)) { "Invalid profile id: ${profile.id}" }
        val ids = readIds().toMutableList()
        if (!ids.contains(profile.id)) ids.add(profile.id)
        store.edit {
            putString(KEY_IDS, ids.joinToString(","))
            if (makeActive || store.getString(KEY_ACTIVE, null).isNullOrBlank()) {
                putString(KEY_ACTIVE, profile.id)
            }
            putString(keyFor(profile.id, "name"), profile.name)
            putString(keyFor(profile.id, "displayName"), profile.displayName)
            putString(keyFor(profile.id, "suffix"), profile.suffix)
            putBoolean(keyFor(profile.id, "exit"), profile.exit)
            putBoolean(keyFor(profile.id, "autostart"), profile.autostart)
        }
    }

    fun setActive(id: String): Boolean {
        if (!validProfileId(id) || !readIds().contains(id)) return false
        store.edit { putString(KEY_ACTIVE, id) }
        return true
    }

    fun updateDisplayName(id: String, displayName: String?) {
        if (!validProfileId(id) || !readIds().contains(id)) return
        store.edit { putString(keyFor(id, "displayName"), displayName) }
    }

    fun updateExit(id: String, exit: Boolean) {
        if (!validProfileId(id) || !readIds().contains(id)) return
        store.edit { putBoolean(keyFor(id, "exit"), exit) }
    }

    fun updateAutostart(id: String, autostart: Boolean) {
        if (!validProfileId(id) || !readIds().contains(id)) return
        store.edit { putBoolean(keyFor(id, "autostart"), autostart) }
    }

    fun deleteProfile(id: String): Boolean {
        if (!validProfileId(id)) return false
        val dir = profileDir(noBackupFilesDir, id)
        if (dir.exists() && !dir.deleteRecursively()) return false

        val ids = readIds().filterNot { it == id }
        val currentActive = store.getString(KEY_ACTIVE, null)
        val nextActive = if (currentActive == id) ids.firstOrNull() else currentActive
        store.edit {
            if (ids.isEmpty()) remove(KEY_IDS) else putString(KEY_IDS, ids.joinToString(","))
            if (nextActive == null) remove(KEY_ACTIVE) else putString(KEY_ACTIVE, nextActive)
            remove(keyFor(id, "name"))
            remove(keyFor(id, "displayName"))
            remove(keyFor(id, "suffix"))
            remove(keyFor(id, "exit"))
            remove(keyFor(id, "autostart"))
        }
        return true
    }

    private fun readIds(): List<String> =
        store.getString(KEY_IDS, null)
            .orEmpty()
            .split(',')
            .map(String::trim)
            .filter { it.isNotEmpty() && validProfileId(it) }
            .distinct()

    private fun readProfile(id: String): Profile = Profile(
        id = id,
        name = store.getString(keyFor(id, "name"), "").orEmpty(),
        displayName = store.getString(keyFor(id, "displayName"), null),
        suffix = store.getString(keyFor(id, "suffix"), null),
        exit = store.getBoolean(keyFor(id, "exit"), false),
        autostart = store.getBoolean(keyFor(id, "autostart"), false),
    )

    companion object {
        private const val KEY_ACTIVE = "active"
        private const val KEY_IDS = "ids"

        private fun keyFor(id: String, field: String) = "p.$id.$field"

        internal fun slugify(hint: String?): String =
            hint.orEmpty()
                .lowercase()
                .replace(Regex("[^a-z0-9_-]+"), "-")
                .trim('-', '_')
                .take(32)
                .trimEnd('-', '_')

        fun from(context: Context): ProfileStore = ProfileStore(
            store = SharedPreferencesKeyValueStore(
                context.getSharedPreferences(PROFILES_PREFS_NAME, Context.MODE_PRIVATE),
            ),
            legacyStore = SharedPreferencesKeyValueStore(
                context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE),
            ),
            noBackupFilesDir = context.noBackupFilesDir,
        )
    }
}
