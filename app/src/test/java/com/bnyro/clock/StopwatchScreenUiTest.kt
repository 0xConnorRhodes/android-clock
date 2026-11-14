package com.bnyro.clock

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.presentation.screens.stopwatch.StopwatchRingTapTag
import com.bnyro.clock.presentation.screens.stopwatch.StopwatchScreenContent
import com.bnyro.clock.presentation.screens.stopwatch.ringMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The hybrid stopwatch screen (semantics level - Robolectric's visibility
 * computation is unreliable, so existence here; real display/overlap checks
 * live in the android-e2e clock scenarios on the AVD):
 * two stopwatches running at once must both appear with their names (the
 * walk use case); the legacy unnamed singleton alone keeps the ring UI.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StopwatchScreenUiTest {
    @get:Rule val rule = createComposeRule()

    private val now = System.currentTimeMillis()
    private fun running(id: String, label: String?, startedAgoMs: Long, sortOrder: Int = 0) =
        StopwatchEntity(
            id = id,
            label = label,
            state = StopwatchStates.RUNNING,
            startedAt = now - startedAgoMs,
            sortOrder = sortOrder,
            updatedAt = 1
        )

    private fun setContent(
        rows: List<StopwatchEntity>,
        onStartDefault: () -> Unit = {},
        onPauseResumeDefault: () -> Unit = {}
    ) {
        rule.setContent {
            StopwatchScreenContent(
                rows = rows,
                now = now,
                onClickSettings = {},
                onStartDefault = onStartDefault,
                onPauseResumeDefault = onPauseResumeDefault,
                onLapDefault = {},
                onStopDefault = {},
                onStartNamed = {},
                onLap = {},
                onPauseResume = {},
                onStop = {}
            )
        }
    }

    private fun hasText(text: String) =
        rule.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun ringTapNearEdgeAlsoToggles() {
        var started = false
        rule.setContent {
            StopwatchScreenContent(
                rows = emptyList(),
                now = now,
                onClickSettings = {},
                onStartDefault = { started = true },
                onPauseResumeDefault = {},
                onLapDefault = {},
                onStopDefault = {},
                onStartNamed = {},
                onLap = {},
                onPauseResume = {},
                onStop = {}
            )
        }
        // off-center, still well inside the ring's bounding square (the tap target)
        rule.onNodeWithTag(StopwatchRingTapTag, useUnmergedTree = true).performTouchInput {
            click(Offset(width * 0.85f, height / 2f))
        }
        rule.runOnIdle { assertTrue(started) }
    }

    @Test
    fun ringTapPausesRunningStopwatch() {
        var paused = false
        setContent(
            listOf(running(StopwatchEntity.ID, null, 5_000)),
            onPauseResumeDefault = { paused = true }
        )
        rule.onNodeWithTag(StopwatchRingTapTag, useUnmergedTree = true)
            .performTouchInput { click(center) }
        rule.runOnIdle { assertTrue(paused) }
    }

    @Test
    fun playPauseButtonStillTogglesWhileRunning() {
        var toggles = 0
        setContent(
            listOf(running(StopwatchEntity.ID, null, 5_000)),
            onPauseResumeDefault = { toggles++ }
        )
        rule.onAllNodesWithContentDescription("Pause", useUnmergedTree = true)
            .onFirst().performClick()
        rule.runOnIdle { assertEquals(1, toggles) }
    }

    @Test
    fun ringTapStartsIdleStopwatch() {
        var started = false
        setContent(emptyList(), onStartDefault = { started = true })
        rule.onNodeWithTag(StopwatchRingTapTag, useUnmergedTree = true)
            .performTouchInput { click(center) }
        rule.runOnIdle { assertTrue(started) }
    }

    @Test
    fun twoNamedStopwatchesShowTogetherWithNames() {
        setContent(
            listOf(
                running("uuid-1", "walk", 90_000),
                running("uuid-2", "laundry", 30_000)
            )
        )
        assertTrue(hasText("walk"))
        assertTrue(hasText("laundry"))
        assertTrue(hasText("New stopwatch"))
    }

    @Test
    fun unnamedStopwatchShowsDefaultLabelInList() {
        setContent(
            listOf(
                running("uuid-1", "walk", 90_000),
                running(StopwatchEntity.ID, null, 10_000)
            )
        )
        assertTrue(hasText("walk"))
        // "Stopwatch" appears as the unnamed card's label (and the top bar title)
        assertTrue(hasText("Stopwatch"))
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
        // ring mode: elapsed digits present (01:02.00 shows as 1:02.00 without hours),
        // no named cards, no list FAB text
        assertTrue(hasText("1")) // minutes
        assertTrue(hasText("02")) // seconds
        assertFalse(hasText("New stopwatch")) // ring mode has no extended FAB text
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
        rule.onAllNodesWithText("New stopwatch", useUnmergedTree = true).onFirst().performClick()
        rule.onNode(hasSetTextAction(), useUnmergedTree = true).performTextInput("stretch")
        rule.onAllNodesWithText("Start", useUnmergedTree = true).onFirst().performClick()
        rule.runOnIdle { assertTrue("stretch" == started) }
    }

    @Test
    fun listShowsDragHandlesAndSortOrder() {
        setContent(
            listOf(
                running("uuid-1", "walk", 90_000, sortOrder = 0),
                running("uuid-2", "laundry", 30_000, sortOrder = 1)
            )
        )
        assertTrue(hasText("walk"))
        assertTrue(hasText("laundry"))
        assertTrue(
            rule.onAllNodesWithContentDescription("Reorder walk", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        )
        assertTrue(
            rule.onAllNodesWithContentDescription("Reorder laundry", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        )
    }
}
