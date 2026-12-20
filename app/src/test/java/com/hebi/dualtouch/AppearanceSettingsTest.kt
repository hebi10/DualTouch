package com.hebi.dualtouch

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class AppearanceSettingsTest {
    @Test fun newAndUpgradedInstallationsStartUnlimitedWithIndicatorsAndNeedCurrentConsent() {
        val previous = preferences(
            "accessibility_disclosure_version" to 3, "accessibility_disclosure_accepted" to true,
            "thumb_size" to 68,
        )
        for (prefs in listOf(preferences(), previous)) {
            val settings = AppearanceSettings(prefs)
            assertEquals(0, settings.runDurationSeconds)
            assertTrue(settings.showTouchIndicator)
            assertFalse(settings.accessibilityDisclosureAccepted)
            settings.accessibilityDisclosureAccepted = true
            assertTrue(AppearanceSettings(prefs).accessibilityDisclosureAccepted)
            settings.accessibilityDisclosureAccepted = false
            assertFalse(AppearanceSettings(prefs).accessibilityDisclosureAccepted)
        }
        assertEquals(68, AppearanceSettings(previous).get().thumbSizeDp)
    }

    @Test fun resettingAppearanceKeepsTheSavedTimerIndicatorAndConsent() {
        val prefs = preferences()
        val settings = AppearanceSettings(prefs)
        settings.accessibilityDisclosureAccepted = true
        settings.showTouchIndicator = false
        for ((seconds, label) in listOf(20 to "20초", 60 to "1분", 300 to "5분", 600 to "10분", 0 to "시간 제한 없음")) {
            settings.runDurationSeconds = seconds
            settings.save(TouchAppearance(thumbSizeDp = 68))
            settings.reset()
            val restored = AppearanceSettings(prefs)
            assertEquals(TouchAppearance(), restored.get())
            assertEquals(seconds, restored.runDurationSeconds)
            assertEquals(label, RunDurations.menuLabel(restored.runDurationSeconds))
            assertFalse(restored.showTouchIndicator)
            assertTrue(restored.accessibilityDisclosureAccepted)
        }
    }

    @Test fun malformedOrUnsupportedDurationsDoNotStartAnUnexpectedTimer() {
        for (invalid in listOf(-1, 1, 61, Int.MAX_VALUE, "20")) {
            val settings = AppearanceSettings(preferences("run_duration_seconds" to invalid))
            assertEquals(0, settings.runDurationSeconds)
        }
        val settings = AppearanceSettings(preferences())
        settings.runDurationSeconds = 20
        settings.runDurationSeconds = 90
        assertEquals(0, settings.runDurationSeconds)
        assertEquals("시간 제한 없음", RunDurations.menuLabel(90))
    }

    // The Android preferences implementation is unavailable in a local JVM test.
    private fun preferences(vararg initial: Pair<String, Any>): SharedPreferences {
        val values = mutableMapOf(*initial)
        val pending = mutableMapOf<String, Any>()
        return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java, SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getAll" -> values.toMap()
                "getInt", "getBoolean" -> values[args[0]] ?: args[1]
                "edit" -> proxy
                "putInt", "putBoolean" -> proxy.also { pending[args[0] as String] = args[1] }
                "apply" -> { values.putAll(pending); pending.clear() }
                else -> error("Unexpected preference call: ${method.name}")
            }
        } as SharedPreferences
    }
}
