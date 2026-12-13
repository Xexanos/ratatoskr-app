/*
 * Ratatoskr Android app
 * Copyright (C) 2026  Ratatoskr contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.xexanos.ratatoskr.ui

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.compose.ui.test.hasImeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.input.ImeAction
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.xexanos.ratatoskr.MainActivity
import io.github.xexanos.ratatoskr.R
import io.github.xexanos.ratatoskr.network.WireFixtures
import io.github.xexanos.ratatoskr.network.testutil.HttpsMockServer
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

/**
 * Captures the store screenshots for `fastlane/metadata/android/en-US/images/phoneScreenshots/`
 * (SPEC section 8) - not a test of anything; it reuses the [AppFlowTest] harness to drive the
 * real screens against a [HttpsMockServer] seeded with generic public-domain example content,
 * then shell-`screencap`s full-screen PNGs to `/data/local/tmp` (a location that survives the
 * app uninstall AGP performs after a connected run - the app's own external files dir does not).
 *
 * Skipped unless explicitly requested, so the regular instrumented runs (local and CI) never
 * pay for it. To (re)capture on a running emulator:
 *
 * ```
 * gradlew :app:connectedDebugAndroidTest \
 *   "-Pandroid.testInstrumentationRunnerArguments.class=io.github.xexanos.ratatoskr.ui.StoreScreenshotsTest" \
 *   "-Pandroid.testInstrumentationRunnerArguments.captureScreenshots=true"
 * adb pull /data/local/tmp/store-screenshots/. \
 *   fastlane/metadata/android/en-US/images/phoneScreenshots/
 * ```
 */
@RunWith(AndroidJUnit4::class)
class StoreScreenshotsTest {

    private val reset = ClearAppStateRule()
    private val server = HttpsMockServer()
    private val compose = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val chain: RuleChain = RuleChain.outerRule(reset).around(server).around(compose)

    private fun str(id: Int): String = compose.activity.getString(id)

    // Generic public-domain example content (SPEC section 8). Every book gets its own generated
    // cover; the first one is the book that gets played.
    private class Book(val id: String, val title: String, val author: String, val durationSeconds: Double, val coverColor: Int) {
        val cover: ByteArray by lazy { GeneratedCovers.png(title, author, coverColor) }

        fun json(progressPositionSeconds: Double? = null) = WireFixtures.libraryItemSummaryJson(
            id, title, author, durationSeconds,
            coverUrl = "/v2/library/items/$id/cover",
            progressPositionSeconds = progressPositionSeconds,
        )
    }

    private val books = listOf(
        Book("b1", "Moby-Dick", "Herman Melville", 77_400.0, 0xFF1F3A5F.toInt()),
        Book("b2", "Pride and Prejudice", "Jane Austen", 41_400.0, 0xFF7A2E3A.toInt()),
        Book("b3", "The Count of Monte Cristo", "Alexandre Dumas", 190_800.0, 0xFF1E5652.toInt()),
        Book("b4", "Frankenstein", "Mary Shelley", 30_600.0, 0xFF3B4A2F.toInt()),
        Book("b5", "Treasure Island", "Robert Louis Stevenson", 27_000.0, 0xFF8A5A1E.toInt()),
        Book("b6", "The Odyssey", "Homer", 43_200.0, 0xFF9C4A2B.toInt()),
        Book("b7", "Jane Eyre", "Charlotte Bronte", 68_400.0, 0xFF4B2E4F.toInt()),
    )
    private val played = books[0]
    private val playedPositionSeconds = 28_800.0
    private val frankenstein = books[3]
    private val janeEyre = books[6]

    // A single @Before: the assume must run before the server seeding, and JUnit 4 gives no
    // ordering guarantee between separate @Before methods.
    @Before
    fun assumeRequestedThenSeedServer() {
        assumeTrue(
            "Screenshot capture only runs when asked: pass the captureScreenshots runner argument.",
            InstrumentationRegistry.getArguments().getString("captureScreenshots") == "true",
        )
        val byId = books.associateBy { it.id }
        server.server.dispatcher = RatatoskrDispatcher(
            speakers = WireFixtures.speakerListJson(
                WireFixtures.speakerJson(id = "s1", name = "Living Room"),
                WireFixtures.speakerJson(id = "s2", name = "Kitchen"),
                WireFixtures.speakerJson(id = "s3", name = "Bedroom"),
                WireFixtures.speakerJson(
                    id = "s4",
                    name = "Downstairs",
                    isGroup = true,
                    members = listOf("Living Room", "Kitchen"),
                ),
            ),
            libraryPage = WireFixtures.libraryPageJson(items = books.map { it.json() }),
            // Most recently listened first: the played book heads the shelf, as it would for a
            // real user who just started it.
            inProgressShelf = WireFixtures.inProgressShelfJson(
                items = listOf(
                    played.json(progressPositionSeconds = playedPositionSeconds),
                    frankenstein.json(progressPositionSeconds = 12_600.0),
                    janeEyre.json(progressPositionSeconds = 51_300.0),
                ),
            ),
            // The session describes the played book: the now-playing screen and the mini player
            // show the embedded item's title and cover.
            sessionDurationSeconds = played.durationSeconds,
            sessionPositionSeconds = playedPositionSeconds,
            sessionItemJson = played.json(),
            // Nothing plays until the flow starts it, as on a real server. A session reported
            // from the first poll on would race the library's initial load, which can drop the
            // mini player; with an unchanging session, no later poll would bring it back.
            sessionActiveAtStart = false,
            cover = { id -> byId[id]?.cover ?: error("no generated cover for item $id") },
        )
    }

    @Test
    fun captureConnectLibraryAndNowPlaying() {
        // Connect screen, with a presentable example URL (never submitted - the real
        // MockWebServer URL replaces it right after the shot).
        compose.awaitText(str(R.string.connect_action_connect))
        compose.onNode(hasSetTextAction()).performTextReplacement("https://ratatoskr.example.com")
        capture("3-connect")

        compose.onNode(hasSetTextAction()).performTextReplacement(server.baseUrl)
        compose.onNodeWithText(str(R.string.connect_action_connect)).performClick()
        compose.awaitText(str(R.string.connect_action_trust))
        compose.onNodeWithText(str(R.string.connect_action_trust)).performClick()
        compose.awaitText(str(R.string.signin_action))
        compose.onNode(hasSetTextAction() and hasImeAction(ImeAction.Next)).performTextInput("alex")
        compose.onNode(hasSetTextAction() and hasImeAction(ImeAction.Done)).performTextInput("secret")
        compose.onNodeWithText(str(R.string.signin_action)).performClick()

        // By title, not by row index: the shelf and the browse list both render library rows,
        // and the session fixture only matches the played book.
        compose.awaitTag(UiTestTags.LIBRARY_ROW)
        compose.onAllNodes(hasTestTag(UiTestTags.LIBRARY_ROW) and hasText(played.title))[0].performClick()
        compose.awaitTag(UiTestTags.SPEAKER_ROW)
        compose.onAllNodesWithTag(UiTestTags.SPEAKER_ROW)[0].performClick()
        compose.awaitContentDescription(str(R.string.nowplaying_action_pause))
        capture("2-nowplaying")

        // Back, not Stop: Now Playing sits directly on Library, and only a running session
        // keeps the mini player docked. The file prefixes are F-Droid's display order, not
        // capture order.
        Espresso.pressBack()
        compose.awaitTag(UiTestTags.LIBRARY_MINIPLAYER)
        compose.awaitText(str(R.string.library_shelf_header))
        capture("1-library")
    }

    /**
     * Full-screen PNG via shell `screencap` (system bars included, like a user's screenshot).
     * F-Droid orders screenshots by filename, hence the numeric prefixes.
     */
    private fun capture(name: String) {
        Espresso.closeSoftKeyboard()
        compose.awaitTagGone(UiTestTags.COVER_LOADING)
        compose.waitForIdle()
        // Let the IME dismissal and any trailing scrim animation finish; idleness alone does
        // not cover window animations outside Compose.
        SystemClock.sleep(400)
        shell("mkdir -p /data/local/tmp/store-screenshots")
        shell("screencap -p /data/local/tmp/store-screenshots/$name.png")
    }

    /** Runs a shell command via UiAutomation and drains its output (which awaits completion). */
    private fun shell(command: String) {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
    }
}
