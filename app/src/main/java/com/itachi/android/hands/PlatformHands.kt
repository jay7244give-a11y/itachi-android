package com.itachi.android.hands

import com.itachi.android.core.guardian.Outcome

data class UiTarget(
    val index: Int,
    val name: String,
    val kind: String,
    val packageName: String,
    val boundsText: String = ""
)

data class ScreenSnapshot(
    val packageName: String,
    val title: String,
    val items: List<UiTarget>
)

/**
 * Platform abstraction for Itachi.Hands so Assistant/Tools remain 100% unit-testable on JVM.
 */
interface PlatformHands {
    fun isAccessibilityReady(): Boolean
    fun openApp(appName: String): Outcome
    fun openUrl(url: String): Outcome
    fun adjustVolume(directionOrPercent: String): Outcome
    fun controlMedia(action: String): Outcome
    fun globalNav(action: String): Outcome // home, back, recents, lock
    fun lookScreen(): ScreenSnapshot?
    fun pressByNumber(number: Int): Outcome
    fun pressByLabel(label: String): Outcome
    fun scrollScreen(down: Boolean): Outcome
    fun typeText(text: String, fieldHint: String? = null): Outcome
}
