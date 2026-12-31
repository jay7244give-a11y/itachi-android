package com.itachi.android

import com.itachi.android.hands.FloatingGestureTracker
import com.itachi.android.hands.FloatingIrisGeometry
import com.itachi.android.hands.FloatingIrisVisualState
import com.itachi.android.service.VoiceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingIrisLogicTest {

    @Test
    fun gestureTrackerSeparatesClickDragAndLongPressWithTouchSlop() {
        val tracker = FloatingGestureTracker(touchSlopPx = 24f)

        // 1. Small jitter within scaledTouchSlop stays CLICK (not accidental drag)
        tracker.onDown(rawX = 500f, rawY = 600f, windowX = 100, windowY = 200)
        assertFalse(tracker.onMove(rawX = 510f, rawY = 612f))
        assertEquals(FloatingGestureTracker.UpOutcome.CLICK, tracker.onUp())

        // 2. Movement beyond scaledTouchSlop transitions to DRAG and blocks long-press
        tracker.onDown(rawX = 500f, rawY = 600f, windowX = 100, windowY = 200)
        assertTrue(tracker.onMove(rawX = 530f, rawY = 605f))
        assertTrue(tracker.isDragging)
        assertFalse(tracker.onLongPressTimeout())
        assertEquals(FloatingGestureTracker.UpOutcome.DRAG_END, tracker.onUp())

        // 3. Holding still until 500ms fires LONG_PRESS and suppresses click/drag afterwards
        tracker.onDown(rawX = 300f, rawY = 400f, windowX = 10, windowY = 20)
        assertFalse(tracker.onMove(rawX = 304f, rawY = 403f))
        assertTrue(tracker.onLongPressTimeout())
        assertTrue(tracker.longPressFired)
        assertFalse(tracker.onMove(rawX = 400f, rawY = 500f))
        assertEquals(FloatingGestureTracker.UpOutcome.LONG_PRESS_CONSUMED, tracker.onUp())
    }

    @Test
    fun edgeSnapPersistsNearestHorizontalSideAndClampsVerticalBounds() {
        val screenW = 1080
        val screenH = 2400
        val eyeSize = 180
        val edgeMargin = 24
        val topMargin = 100
        val bottomMargin = 200

        // Released on left half -> snaps to left edge margin, clamps Y below top margin
        val leftSnap = FloatingIrisGeometry.computeSnapTarget(
            currentX = 200,
            currentY = -50,
            screenWidth = screenW,
            screenHeight = screenH,
            eyeSizePx = eyeSize,
            edgeMarginPx = edgeMargin,
            topMarginPx = topMargin,
            bottomMarginPx = bottomMargin
        )
        assertFalse(leftSnap.dockedRight)
        assertEquals(edgeMargin, leftSnap.x)
        assertEquals(topMargin, leftSnap.y)

        // Released on right half -> snaps to right edge margin, clamps Y above bottom margin
        val rightSnap = FloatingIrisGeometry.computeSnapTarget(
            currentX = 720,
            currentY = 2500,
            screenWidth = screenW,
            screenHeight = screenH,
            eyeSizePx = eyeSize,
            edgeMarginPx = edgeMargin,
            topMarginPx = topMargin,
            bottomMarginPx = bottomMargin
        )
        assertTrue(rightSnap.dockedRight)
        assertEquals(screenW - eyeSize - edgeMargin, rightSnap.x)
        assertEquals(screenH - eyeSize - bottomMargin, rightSnap.y)
    }

    @Test
    fun visualStateMapsVoiceAssistantHaltedAndErrorFlashCorrectly() {
        assertEquals(
            FloatingIrisVisualState.IDLE,
            FloatingIrisGeometry.resolveVisualState(VoiceMode.IDLE, "idle", halted = false, errorFlashActive = false)
        )
        assertEquals(
            FloatingIrisVisualState.LISTENING,
            FloatingIrisGeometry.resolveVisualState(VoiceMode.LISTENING, "idle", halted = false, errorFlashActive = false)
        )
        assertEquals(
            FloatingIrisVisualState.THINKING,
            FloatingIrisGeometry.resolveVisualState(VoiceMode.IDLE, "thinking", halted = false, errorFlashActive = false)
        )
        assertEquals(
            FloatingIrisVisualState.SPEAKING,
            FloatingIrisGeometry.resolveVisualState(VoiceMode.SPEAKING, "idle", halted = false, errorFlashActive = false)
        )
        assertEquals(
            FloatingIrisVisualState.ERROR_FLASH,
            FloatingIrisGeometry.resolveVisualState(VoiceMode.LISTENING, "idle", halted = false, errorFlashActive = true)
        )
        assertEquals(
            FloatingIrisVisualState.ERROR_FLASH,
            FloatingIrisGeometry.resolveVisualState(VoiceMode.IDLE, "idle", halted = true, errorFlashActive = false)
        )
    }
}
