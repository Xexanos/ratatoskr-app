/*
 * Ratatoskr Android app
 * Copyright (C) 2026  Ratatoskr contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.xexanos.ratatoskr.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SpeakerGroup
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.xexanos.ratatoskr.R
import io.github.xexanos.ratatoskr.ui.theme.RatatoskrTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * That a whole-screen failure announces itself and an emptiness does not (issue #151). The
 * goldens freeze the frame but not the live region, so nothing else in the suite would notice
 * either one changing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CenteredStateTest {

    @get:Rule
    val compose = createComposeRule()

    private fun str(id: Int): String = RuntimeEnvironment.getApplication().getString(id)

    private fun liveRegions() =
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))

    @Test
    fun `a whole-screen failure announces what failed and why`() {
        compose.setContent {
            RatatoskrTheme {
                ErrorState(title = "Couldn't load speakers", body = "The server is unreachable.", onRetry = {})
            }
        }

        liveRegions().assertCountEquals(1)
        liveRegions()[0].assert(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
        )
        liveRegions()[0].assert(hasText("Couldn't load speakers"))
        liveRegions()[0].assert(hasText("The server is unreachable."))
    }

    @Test
    fun `the retry stays its own button`() {
        var retries = 0
        compose.setContent {
            RatatoskrTheme {
                ErrorState(title = "Couldn't load speakers", body = "The server is unreachable.", onRetry = { retries++ })
            }
        }

        // The announcing node is the message, not the action: merging the button into it would
        // leave TalkBack users a single stop that reads the failure but cannot retry it.
        liveRegions()[0].assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Role))
        liveRegions()[0].assert(hasClickAction().not())
        compose.onNodeWithText(str(R.string.action_retry)).performClick()

        assertEquals(1, retries)
    }

    @Test
    fun `an emptiness without a retry announces nothing`() {
        compose.setContent {
            RatatoskrTheme {
                EmptyState(icon = Icons.Outlined.SpeakerGroup, title = "Nothing here", body = "Try another search.")
            }
        }

        liveRegions().assertCountEquals(0)
    }

    @Test
    fun `an emptiness with a retry announces nothing`() {
        compose.setContent {
            RatatoskrTheme {
                EmptyState(
                    icon = Icons.Outlined.SpeakerGroup,
                    title = "No speakers found",
                    body = "Check that your speakers are on.",
                    onRetry = {},
                )
            }
        }

        liveRegions().assertCountEquals(0)
    }
}
