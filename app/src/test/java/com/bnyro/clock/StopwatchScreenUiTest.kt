package com.bnyro.clock

import android.content.Context
import android.provider.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.presentation.screens.stopwatch.StopwatchRingGlowTag
import com.bnyro.clock.presentation.screens.stopwatch.StopwatchRingTapTag
import com.bnyro.clock.presentation.screens.stopwatch.StopwatchScreenContent
import com.bnyro.clock.presentation.screens.stopwatch.ringMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import androidx.test.core.app.ApplicationProvider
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
    fun ringGlowLayerAbsentInListMode() {
        setContent(listOf(running("uuid-1", "walk", 90_000)))
        assertTrue(
            rule.onAllNodesWithTag(StopwatchRingGlowTag, useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty()
        )
    }

    @Test
    fun ringGlowLayerPresentInRingMode() {
        setContent(listOf(running(StopwatchEntity.ID, null, 5_000)))
        // mounted from the start, alpha 0 until a circle tap
        assertTrue(
            rule.onAllNodesWithTag(StopwatchRingGlowTag, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        )
    }

    @Test
    fun rapidDoubleRingTapTogglesTwiceCleanly() {
        var toggles = 0
        setContent(
            listOf(running(StopwatchEntity.ID, null, 5_000)),
            onPauseResumeDefault = { toggles++ }
        )
        val ring = rule.onNodeWithTag(StopwatchRingTapTag, useUnmergedTree = true)
        ring.performTouchInput { click(center) } // starts the glow mid-animation
        ring.performTouchInput { click(center) } // second tap mid-glow: restart, no stacking
        rule.runOnIdle { assertEquals(2, toggles) }
    }

    @Test
    fun ringTapLightsInteriorGlow() {
        // Dark scheme so the white glow shifts pixels measurably. Pause the
        // frame clock to sample mid-fade deterministically. Robolectric starts
        // with the animator duration scale at 0 - set it to 1 or the glow's
        // tween (correctly, per platform behavior) finishes instantly.
        Settings.Global.putFloat(
            ApplicationProvider.getApplicationContext<Context>().contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        )
        rule.mainClock.autoAdvance = false
        var toggles = 0
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                StopwatchScreenContent(
                    rows = listOf(running(StopwatchEntity.ID, null, 5_000)),
                    now = now,
                    onClickSettings = {},
                    onStartDefault = {},
                    onPauseResumeDefault = { toggles++ },
                    onLapDefault = {},
                    onStopDefault = {},
                    onStartNamed = {},
                    onLap = {},
                    onPauseResume = {},
                    onStop = {}
                )
            }
        }
        rule.waitForIdle()
        val node = rule.onNodeWithTag(StopwatchRingTapTag, useUnmergedTree = true)
            .fetchSemanticsNode()
        val ringCenter = node.boundsInRoot.center
        // sample point inside the circle, off the digits: a quarter-radius step
        // on the diagonal lands at ~35% radius - glow visible, digits untouched
        val radius = node.size.width / 2f
        val sample = Offset(
            ringCenter.x + radius * 0.25f,
            ringCenter.y + radius * 0.25f
        )

        fun luma(): Int {
            val c = rule.onRoot().captureToImage().asAndroidBitmap()
                .getPixel(sample.x.toInt(), sample.y.toInt())
            return (((c shr 16) and 0xff) + ((c shr 8) and 0xff) + (c and 0xff)) / 3
        }

        val before = luma()
        rule.onNodeWithTag(StopwatchRingTapTag, useUnmergedTree = true)
            .performTouchInput { click(center) }
        assertEquals("tap must fire under the paused clock", 1, toggles)
        // pump the main dispatcher so the LaunchedEffect launches and the
        // Animatable registers its first frame, then advance to near-peak
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(150L) // past the fade-in peak
        rule.waitForIdle()
        val during = luma()
        rule.mainClock.advanceTimeBy(600L) // glow fully faded out
        rule.waitForIdle()
        val settled = luma()

        assertTrue(
            "glow must brighten the interior (before=$before during=$during)",
            during > before + 4
        )
        assertTrue(
            "glow must fade back out (during=$during settled=$settled)",
            settled < during
        )
        rule.mainClock.autoAdvance = true
    }

    @Test
    fun ringGlowCentersOnTheTapPointNotTheCircleCenter() {
        // Two clearly off-center taps, mirrored across the circle center. The
        // glow must bloom at whichever point was tapped LAST: bright at the
        // tap point, dark at the mirrored point - then swap when the second
        // tap restarts the glow centered on the new tap point.
        Settings.Global.putFloat(
            ApplicationProvider.getApplicationContext<Context>().contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        )
        rule.mainClock.autoAdvance = false
        var toggles = 0
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                StopwatchScreenContent(
                    rows = listOf(running(StopwatchEntity.ID, null, 5_000)),
                    now = now,
                    onClickSettings = {},
                    onStartDefault = {},
                    onPauseResumeDefault = { toggles++ },
                    onLapDefault = {},
                    onStopDefault = {},
                    onStartNamed = {},
                    onLap = {},
                    onPauseResume = {},
                    onStop = {}
                )
            }
        }
        rule.waitForIdle()
        val node = rule.onNodeWithTag(StopwatchRingTapTag, useUnmergedTree = true)
            .fetchSemanticsNode()
        val origin = node.boundsInRoot.topLeft
        // Mirror-image diagonal points, ~62% of the radius from the center:
        // well inside the circle, vertically clear of the centered digits.
        // They are also >1 radius apart, so v28's falloff measured from the
        // tap makes the mirrored point fully transparent.
        val tapA = Offset(node.size.width * 0.72f, node.size.height * 0.28f)
        val tapB = Offset(node.size.width * 0.28f, node.size.height * 0.72f)

        fun lumaAt(local: Offset): Int {
            val p = origin + local
            val c = rule.onRoot().captureToImage().asAndroidBitmap()
                .getPixel(p.x.toInt(), p.y.toInt())
            return (((c shr 16) and 0xff) + ((c shr 8) and 0xff) + (c and 0xff)) / 3
        }

        val ring = rule.onNodeWithTag(StopwatchRingTapTag, useUnmergedTree = true)
        val aBefore = lumaAt(tapA)
        val bBefore = lumaAt(tapB)

        // Tap near A, sample at the fade-in peak
        ring.performTouchInput { click(tapA) }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(150L)
        rule.waitForIdle()
        val aDuring = lumaAt(tapA)
        val bDuring = lumaAt(tapB)
        assertTrue(
            "glow must brighten near the tap point (a before=$aBefore during=$aDuring)",
            aDuring > aBefore + 15
        )
        assertTrue(
            "opposite point must stay dark when the glow centers on the tap " +
                "(b before=$bBefore during=$bDuring)",
            bDuring < bBefore + 10
        )

        // Second tap at B mid-glow: restart, now centered on B instead of A
        ring.performTouchInput { click(tapB) }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(150L)
        rule.waitForIdle()
        val aAfter = lumaAt(tapA)
        val bAfter = lumaAt(tapB)
        assertTrue(
            "restart must light the new tap point (b before=$bBefore after=$bAfter)",
            bAfter > bBefore + 15
        )
        assertTrue(
            "previous tap point must fall back dark after the restart " +
                "(a before=$aBefore after=$aAfter)",
            aAfter < aBefore + 10
        )
        rule.runOnIdle { assertEquals(2, toggles) }
        rule.mainClock.autoAdvance = true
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
