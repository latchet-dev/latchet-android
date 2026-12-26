package dev.latchet.app

import org.junit.Assert.*
import org.junit.Test

class SplitTunnelTest {
    private val selfPkg = "dev.latchet.app"

    @Test fun normalizeFiltersOutSelfAndBlankPackages() {
        val result = normalizeExcludedPackages(
            listOf(" com.chase.sig.android ", "", "   ", selfPkg, "com.netflix.mediaclient"),
            selfPkg,
        )
        assertEquals(setOf("com.chase.sig.android", "com.netflix.mediaclient"), result)
    }

    @Test fun toggleAddsAndRemovesPackagesWhileIgnoringSelfAndBlank() {
        val added = toggleExcludedPackage(emptySet(), "com.chase.sig.android", selfPkg)
        assertEquals(setOf("com.chase.sig.android"), added)

        val second = toggleExcludedPackage(added, "com.netflix.mediaclient", selfPkg)
        assertEquals(setOf("com.chase.sig.android", "com.netflix.mediaclient"), second)

        val removed = toggleExcludedPackage(second, "com.chase.sig.android", selfPkg)
        assertEquals(setOf("com.netflix.mediaclient"), removed)

        assertEquals(removed, toggleExcludedPackage(removed, selfPkg, selfPkg))
        assertEquals(removed, toggleExcludedPackage(removed, "  ", selfPkg))
    }

    @Test fun partitionAppsPinsExcludedAboveOthersAndSortsAlphabetically() {
        val apps = listOf(
            LaunchableApp("com.termux", "Termux"),
            LaunchableApp("com.netflix.mediaclient", "Netflix"),
            LaunchableApp(selfPkg, "Latchet"),
            LaunchableApp("com.chase.sig.android", "Chase"),
            LaunchableApp("org.mozilla.firefox", "Firefox"),
            LaunchableApp("com.spotify.music", "Spotify"),
        )
        val partitioned = partitionApps(
            apps = apps,
            excludedPackages = setOf("com.netflix.mediaclient", "com.chase.sig.android", selfPkg),
            query = "",
            selfPackage = selfPkg,
        )
        assertEquals(
            listOf("com.chase.sig.android", "com.netflix.mediaclient"),
            partitioned.excluded.map { it.packageName },
        )
        assertEquals(
            listOf("org.mozilla.firefox", "com.spotify.music", "com.termux"),
            partitioned.other.map { it.packageName },
        )
    }

    @Test fun partitionAppsFiltersByDisplayNameAndPackageNameCaseInsensitively() {
        val apps = listOf(
            LaunchableApp("com.chase.sig.android", "Chase"),
            LaunchableApp("com.netflix.mediaclient", "Netflix"),
            LaunchableApp("com.google.android.apps.chromecast.app", "Google Home"),
            LaunchableApp("org.mozilla.firefox", "Firefox"),
        )
        val excluded = setOf("com.chase.sig.android")

        val byLabel = partitionApps(apps, excluded, "  home ", selfPkg)
        assertTrue(byLabel.excluded.isEmpty())
        assertEquals(listOf("com.google.android.apps.chromecast.app"), byLabel.other.map { it.packageName })

        val byPackage = partitionApps(apps, excluded, "MOZILLA", selfPkg)
        assertTrue(byPackage.excluded.isEmpty())
        assertEquals(listOf("org.mozilla.firefox"), byPackage.other.map { it.packageName })

        val matchingExcluded = partitionApps(apps, excluded, "sig.android", selfPkg)
        assertEquals(listOf("com.chase.sig.android"), matchingExcluded.excluded.map { it.packageName })
        assertTrue(matchingExcluded.other.isEmpty())

        val noMatches = partitionApps(apps, excluded, "nonexistent", selfPkg)
        assertTrue(noMatches.excluded.isEmpty())
        assertTrue(noMatches.other.isEmpty())
    }

    @Test fun applyExcludedAppsAlwaysExcludesSelfFirstAndCollectsUninstalledPackages() {
        val calls = mutableListOf<String>()
        val installed = setOf(selfPkg, "com.chase.sig.android", "com.netflix.mediaclient")
        val result = applyExcludedApps(
            selfPackage = selfPkg,
            excludedPackages = setOf(
                "com.netflix.mediaclient",
                "com.uninstalled.bank",
                "com.chase.sig.android",
                selfPkg,
            ),
        ) { pkg ->
            calls += pkg
            pkg in installed
        }

        assertEquals(selfPkg, calls.first())
        assertEquals(
            listOf(selfPkg, "com.chase.sig.android", "com.netflix.mediaclient", "com.uninstalled.bank"),
            calls,
        )
        assertEquals(setOf("com.chase.sig.android", "com.netflix.mediaclient"), result.applied)
        assertEquals(setOf("com.uninstalled.bank", selfPkg), result.stale)
    }

    @Test fun applyExcludedAppsStillExcludesSelfWhenUserExclusionSetIsEmpty() {
        val calls = mutableListOf<String>()
        val result = applyExcludedApps(selfPkg, emptySet()) { pkg ->
            calls += pkg
            true
        }
        assertEquals(listOf(selfPkg), calls)
        assertTrue(result.applied.isEmpty())
        assertTrue(result.stale.isEmpty())
    }
}
