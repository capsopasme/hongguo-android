package com.hongguo.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackgroundPlaySettingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun missingPreferenceDefaultsOnAndBothChoicesSurviveReopening() {
        val app = compose.activity.application
        val preferences = app.getSharedPreferences(ThemePreferences.FILE, 0)
        val key = "background_play_enabled"
        val previous = if (preferences.contains(key)) preferences.getBoolean(key, false) else null
        fun assertRestored(expected: Boolean) = compose.runOnIdle {
            val store = ViewModelStore()
            try {
                val model = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[HongguoViewModel::class.java]
                assertEquals(expected, model.state.value.backgroundPlay)
            } finally { store.clear() }
        }

        try {
            preferences.edit().remove(key).apply()
            val model = compose.runOnIdle { ViewModelProvider(compose.activity)[HongguoViewModel::class.java] }
            compose.setContent {
                HongguoTheme(applyToWindow = false) {
                    PlaybackSettingsScreen(model.state.collectAsState().value, model, onBack = {})
                }
            }
            compose.onNodeWithText("后台播放").performScrollTo().assertExists()
            val toggle = compose.onNodeWithTag("settings_background_play")
            toggle.performScrollTo().assertIsOn().performClick().assertIsOff()
            assertRestored(false)
            toggle.performClick().assertIsOn()
            assertRestored(true)
        } finally {
            val edit = preferences.edit()
            if (previous == null) edit.remove(key) else edit.putBoolean(key, previous)
            edit.apply()
        }
    }
}
