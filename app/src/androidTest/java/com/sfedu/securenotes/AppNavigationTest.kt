package com.sfedu.securenotes

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
    fun listShowsEmptyStateAndContainerSurvivesRecreation() {
        val application = composeRule.activity.application as SecureNotesApplication
        val container = application.container

        composeRule.onNodeWithText(composeRule.activity.getString(R.string.notes_title))
            .assertIsDisplayed()
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.notes_empty_title))
            .assertIsDisplayed()

        composeRule.activityRule.scenario.recreate()

        composeRule.onNodeWithText(composeRule.activity.getString(R.string.notes_title))
            .assertIsDisplayed()
        assertSame(container, (composeRule.activity.application as SecureNotesApplication).container)
    }

    @Test
    fun createNoteOpensDetail() {
        composeRule.onNodeWithContentDescription(
            composeRule.activity.getString(R.string.notes_create_content_description)
        ).performClick()

        composeRule.onNodeWithText(composeRule.activity.getString(R.string.note_detail_title))
            .assertIsDisplayed()
    }
}