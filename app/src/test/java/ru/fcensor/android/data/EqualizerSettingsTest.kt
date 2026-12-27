package ru.fcensor.android.data

import org.junit.Assert.*
import org.junit.Test
import ru.fcensor.android.player.dsp.EQResponse

class EqualizerSettingsTest {
    @Test fun legacyTenBandMigrationInterpolatesOnLogFrequency() {
        val legacy = listOf(-10.0, -8.0, -6.0, -4.0, -2.0, 0.0, 2.0, 4.0, 6.0, 8.0)
        val migrated = EqualizerSettings.normalizedGlobalGains(legacy)
        assertEquals(6, migrated.size)
        assertEquals(-8.14, migrated[0], .02)
        assertEquals(-4.0, migrated[1], 0.0)
        assertEquals(0.0, migrated[2], 0.0)
        assertEquals(4.643856, migrated[3], .00001)
        assertEquals(6.643856, migrated[4], .00001)
        assertEquals(7.169925, migrated[5], .00001)
    }

    @Test fun sameTrackIdCombinesGlobalAndTrackBandsWithHeadroom() {
        val profile = EQTrackProfile(true, listOf(EQBand(gain = 6.0)))
        val settings = EqualizerSettings(true, EQPreset.BASS.gains, mapOf("track:1" to profile))
        val replacement = settings.configurationFor("track:1")
        val original = settings.configurationFor("track:1")
        assertEquals(replacement, original)
        assertEquals(7, original.bands.size)
        assertTrue(original.enabled && original.preampDB < -5.0)
        assertEquals(6, settings.configurationFor("different-track").bands.size)
        assertEquals(0, EqualizerSettings().configurationFor("track:1").bands.size)
    }

    @Test fun normalizationBoundsDynamicValuesAndDoesNotMutateInputCollections() {
        val bands = mutableListOf(EQBand(id = "one", frequency = Double.NaN, gain = 100.0, q = 0.0,
            dynamic = true, ratio = 100.0, attack = 0.0, release = Double.NaN),
            EQBand(id = "one"), EQBand(id = "two", type = EQFilterType.HIGH_PASS, gain = 5.0, dynamic = true))
        val normalized = EQTrackProfile(true, bands).normalized()
        bands.clear()
        assertEquals(2, normalized.bands.size)
        with(normalized.bands[0]) {
            assertEquals(1000.0, frequency, 0.0); assertEquals(12.0, gain, 0.0)
            assertEquals(.1, q, 0.0); assertEquals(12.0, ratio, 0.0); assertEquals(1.0, attack, 0.0)
            assertEquals(180.0, release, 0.0)
        }
        assertFalse(normalized.bands[1].dynamic)
        assertEquals(0.0, normalized.bands[1].gain, 0.0)
        assertEquals(8, EQTrackProfile(true, List(20) { EQBand(id = "$it") }).normalized().bands.size)
    }

    @Test fun jsonRoundTripKeepsEveryParametricFieldAndGlobalGains() {
        val band = EQBand(id = "stable-id", type = EQFilterType.BELL, frequency = 723.0, gain = -3.2,
            q = 2.3, dynamic = true, threshold = -18.0, ratio = 4.2, attack = 4.0, release = 450.0)
        val profiles = mapOf("600000001000091" to EQTrackProfile(true, listOf(band)))
        assertEquals(profiles, EqualizerJson.readProfiles(EqualizerJson.profiles(profiles)))
        val global = EqualizerSettings(true, EQPreset.CLEAR.gains)
        val decoded = EqualizerJson.readGlobal(EqualizerJson.global(global))
        assertEquals(global.globalEnabled, decoded.first)
        assertEquals(global.globalGains, decoded.second)
    }

    @Test fun bellGraphHasExpectedCentreAndHeadroomProtectsCombinedPeaks() {
        val bands = listOf(EQBand(frequency = 1000.0, gain = 9.0), EQBand(frequency = 1000.0, gain = 3.0))
        assertEquals(12.0, EQResponse.decibels(1000.0, bands), .00001)
        assertTrue(EQResponse.headroomDB(bands) < -12.0)
        assertEquals(0.0, EQResponse.headroomDB(listOf(EQBand(gain = -12.0))), 0.0)
    }

    @Test fun queuePreparationSharesGlobalCurveAndInvalidatesOnlyChangedProfile() {
        val cache = EqualizerConfigurationCache()
        val profile = EQTrackProfile(true, listOf(EQBand(id = "one", gain = -6.0)))
        val initial = EqualizerSettings(true, EQPreset.BASS.gains, mapOf("custom" to profile)).normalized()
        val global = cache.configurationFor(initial, "plain")
        repeat(1000) { assertSame(global, cache.configurationFor(initial, "track:$it")) }
        val custom = cache.configurationFor(initial, "custom")
        assertNotSame(global, custom)
        val edited = initial.copy(tracks = mapOf("custom" to profile.copy(bands = listOf(EQBand(id = "one", gain = -9.0)))))
        assertSame(global, cache.configurationFor(edited, "plain"))
        assertNotSame(custom, cache.configurationFor(edited, "custom"))
        assertNotSame(global, cache.configurationFor(edited.copy(globalGains = EQPreset.CLEAR.gains), "plain"))
    }
}
