package com.sfedu.securenotes

import androidx.annotation.StringRes
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.sfedu.securenotes.app.SecureNotesApplication
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppNavigationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun demoSupportsButtonAndSystemBack() {
        nodeWithText(R.string.app_name).assertIsDisplayed()

        nodeWithText(R.string.open_navigation_demo).performClick()
        nodeWithText(R.string.navigation_demo_title).assertIsDisplayed()
        nodeWithText(R.string.navigation_demo_back).performClick()
        nodeWithText(R.string.app_name).assertIsDisplayed()

        nodeWithText(R.string.open_navigation_demo).performClick()
        nodeWithText(R.string.navigation_demo_title).assertIsDisplayed()
        pressBack()
        nodeWithText(R.string.app_name).assertIsDisplayed()
    }

    @Test
    fun activityRecreationKeepsDestinationAndAppContainer() {
        val application = composeRule.activity.application as SecureNotesApplication
        val container = application.container

        nodeWithText(R.string.open_navigation_demo).performClick()
        nodeWithText(R.string.navigation_demo_title).assertIsDisplayed()
        composeRule.activityRule.scenario.recreate()

        nodeWithText(R.string.navigation_demo_title).assertIsDisplayed()
        assertSame(container, (composeRule.activity.application as SecureNotesApplication).container)

        pressBack()
        nodeWithText(R.string.app_name).assertIsDisplayed()
    }

    private fun nodeWithText(@StringRes text: Int) =
        composeRule.onNodeWithText(composeRule.activity.getString(text))
}
