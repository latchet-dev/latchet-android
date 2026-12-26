package dev.latchet.app

import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build

internal const val EXCLUDED_APPS_KEY = "excluded_apps"
internal const val EXCLUDED_APPS_RELOAD_DEBOUNCE_MS = 350L

internal data class LaunchableApp(
    val packageName: String,
    val label: String,
)

internal data class PartitionedApps(
    val excluded: List<LaunchableApp>,
    val other: List<LaunchableApp>,
)

internal data class ExcludedApplyResult(
    val applied: Set<String>,
    val stale: Set<String>,
)

internal fun normalizeExcludedPackages(packages: Collection<String>, selfPackage: String): Set<String> =
    packages.asSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && it != selfPackage }
        .toSet()

internal fun toggleExcludedPackage(current: Set<String>, packageName: String, selfPackage: String): Set<String> {
    val pkg = packageName.trim()
    if (pkg.isEmpty() || pkg == selfPackage) return normalizeExcludedPackages(current, selfPackage)
    val normalized = normalizeExcludedPackages(current, selfPackage)
    return if (pkg in normalized) normalized - pkg else normalized + pkg
}

internal fun partitionApps(
    apps: List<LaunchableApp>,
    excludedPackages: Set<String>,
    query: String,
    selfPackage: String,
): PartitionedApps {
    val needle = query.trim()
    val excludedSet = normalizeExcludedPackages(excludedPackages, selfPackage)
    val comparator = compareBy<LaunchableApp>({ it.label.lowercase() }, { it.packageName.lowercase() })
    val excluded = ArrayList<LaunchableApp>()
    val other = ArrayList<LaunchableApp>()
    for (app in apps) {
        if (app.packageName == selfPackage) continue
        if (needle.isNotEmpty() &&
            !app.label.contains(needle, ignoreCase = true) &&
            !app.packageName.contains(needle, ignoreCase = true)
        ) {
            continue
        }
        if (app.packageName in excludedSet) excluded += app else other += app
    }
    excluded.sortWith(comparator)
    other.sortWith(comparator)
    return PartitionedApps(excluded = excluded, other = other)
}

/**
 * Always excludes [selfPackage] first so control traffic and DNS forwarding never loop into TUN,
 * then applies each user-excluded package via [disallow]. Packages for which [disallow] returns
 * false (e.g. uninstalled) are collected in [ExcludedApplyResult.stale] without failing setup.
 */
internal fun applyExcludedApps(
    selfPackage: String,
    excludedPackages: Set<String>,
    disallow: (String) -> Boolean,
): ExcludedApplyResult {
    disallow(selfPackage)
    val applied = LinkedHashSet<String>()
    val stale = LinkedHashSet<String>()
    for (raw in excludedPackages.sorted()) {
        val pkg = raw.trim()
        if (pkg.isEmpty() || pkg == selfPackage) {
            stale += raw
            continue
        }
        if (disallow(pkg)) applied += pkg else stale += raw
    }
    return ExcludedApplyResult(applied = applied, stale = stale)
}

internal fun readExcludedApps(prefs: SharedPreferences, selfPackage: String): Set<String> =
    normalizeExcludedPackages(prefs.getStringSet(EXCLUDED_APPS_KEY, emptySet()).orEmpty(), selfPackage)

internal fun writeExcludedApps(prefs: SharedPreferences, packages: Set<String>, selfPackage: String) {
    val normalized = normalizeExcludedPackages(packages, selfPackage)
    prefs.edit().putStringSet(EXCLUDED_APPS_KEY, HashSet(normalized)).apply()
}

internal fun loadLaunchableApps(packageManager: PackageManager, selfPackage: String): List<LaunchableApp> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = if (Build.VERSION.SDK_INT >= 33) {
        packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
    } else {
        @Suppress("DEPRECATION")
        packageManager.queryIntentActivities(intent, 0)
    }
    val byPackage = LinkedHashMap<String, LaunchableApp>()
    for (info in resolved) {
        val pkg = info.activityInfo?.packageName?.takeIf(String::isNotBlank) ?: continue
        if (pkg == selfPackage || pkg in byPackage) continue
        val label = info.loadLabel(packageManager)?.toString()?.trim().orEmpty().ifEmpty { pkg }
        byPackage[pkg] = LaunchableApp(packageName = pkg, label = label)
    }
    return byPackage.values.sortedWith(compareBy({ it.label.lowercase() }, { it.packageName.lowercase() }))
}
