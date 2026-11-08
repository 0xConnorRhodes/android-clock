package com.bnyro.clock

import androidx.compose.ui.semantics.Text
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyText
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.presentation.screens.stopwatch.StopwatchScreenContent
import com.bnyro.clock.presentation.screens.stopwatch.ringMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The hybrid stopwatch screen: two stopwatches running at once must both show
 * with their names (the walk use case); the legacy unnamed singleton alone
 * keeps the ring UI. Layout regression guard for the multi-stopwatch UI.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StopwatchScreenUiTest {
    @get:Rule val rule = createComposeRule()

    private val now = System.currentTimeMillis()
    private fun running(id: String, label: String?, startedAgoMs: Long) = StopwatchEntity(
        id = id,
        label = label,
        state = StopwatchStates.RUNNING,
        startedAt = now - startedAgoMs,
        updatedAt = 1
    )

    private fun setContent(rows: List<StopwatchEntity>) {
        rule.setContent {
            StopwatchScreenContent(
                rows = rows,
                now = now,
                onClickSettings = {},
                onStartDefault = {},
                onPauseResumeDefault = {},
                onLapDefault = {},
                onStopDefault = {},
                onStartNamed = {},
                onLap = {},
                onPauseResume = {},
                onStop = {}
            )
        }
    }

    @Test
    fun twoNamedStopwatchesShowTogetherWithNames() {
        setContent(
            listOf(
                running("uuid-1", "walk", 90_000),
                running("uuid-2", "laundry", 30_000)
            )
        )
        rule.onNodeWithText("walk").assertIsDisplayed()
        rule.onNodeWithText("laundry").assertIsDisplayed()
        rule.onAllNodes(hasAnyText(), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .forEach { node ->
                val t = node.config.getOrNull(Text)
                println("DEBUG-NODE '$t' bounds=${node.boundsInRoot}")
            }
        rule.onNodeWithText("New stopwatch").assertIsDisplayed()
    }

    @Test
    fun unnamedStopwatchShowsDefaultLabelInList() {
        setContent(
            listOf(
                running("uuid-1", "walk", 90_000),
                running(StopwatchEntity.ID, null, 10_000)
            )
        )
        rule.onNodeWithText("walk").assertIsDisplayed()
        // "Stopwatch" appears at least as the unnamed card's label (and the top bar title)
        assertTrue(rule.onAllNodesWithText("Stopwatch").fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun loneUnnamedSingletonUsesRingMode() {
        assertTrue(ringMode(emptyList()))
        assertTrue(ringMode(listOf(running(StopwatchEntity.ID, null, 5_000))))
        assertFalse(ringMode(listOf(running(StopwatchEntity.ID, "named default", 5_000))))
        assertFalse(
            ringMode(
                listOf(running(StopwatchEntity.ID, null, 5_000), running("uuid", "walk", 5_000))
            )
        )
        setContent(listOf(running(StopwatchEntity.ID, null, 62_000)))
        // ring mode: big elapsed time (01:02.00), no card list
        rule.onNodeWithText("01").assertIsDisplayed()
        rule.onNodeWithText("02").assertIsDisplayed()
        rule.onNodeWithText("walk").assertDoesNotExist()
    }

    @Test
    fun startDialogCreatesNamedStopwatch() {
        var started: String? = null
        rule.setContent {
            StopwatchScreenContent(
                rows = listOf(running("uuid-1", "walk", 90_000)),
                now = now,
                onClickSettings = {},
                onStartDefault = {},
                onPauseResumeDefault = {},
                onLapDefault = {},
                onStopDefault = {},
                onStartNamed = { started = it },
                onLap = {},
                onPauseResume = {},
                onStop = {}
            )
        }
        rule.onNodeWithText("New stopwatch").performClick()
        rule.onNode(hasSetTextAction()).performTextInput("stretch")
        rule.onNodeWithText("Start").performClick()
        rule.runOnIdle { assertTrue("stretch" == started) }
    }
}
