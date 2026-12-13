/*
 * Ratatoskr Android app
 * Copyright (C) 2026  Ratatoskr contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.xexanos.ratatoskr.ui.speakers

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.github.xexanos.ratatoskr.R
import io.github.xexanos.ratatoskr.network.domain.RatatoskrError
import io.github.xexanos.ratatoskr.ui.UiError
import io.github.xexanos.ratatoskr.ui.theme.RatatoskrTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * That a failed speaker load announces itself and "no speakers found" does not (issue #151).
 * Both are centred whole-screen states with a retry, so only their semantics tell them apart.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeakersScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private fun str(id: Int): String = RuntimeEnvironment.getApplication().getString(id)

    private fun speakers(state: SpeakersUiState) {
        compose.setContent {
            RatatoskrTheme { SpeakersScreen(state = state, onSelectSpeaker = {}, onRetry = {}) }
        }
    }

    private fun liveRegions() =
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))

    @Test
    fun `a failed speaker load announces itself`() {
        speakers(SpeakersUiState(loading = false, error = UiError.Domain(RatatoskrError.Network(IOException()))))

        liveRegions().assertCountEquals(1)
        liveRegions()[0].assert(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
        )
        liveRegions()[0].assert(hasText(str(R.string.speakers_error_title)))
        liveRegions()[0].assert(hasText(str(R.string.error_network)))
    }

    @Test
    fun `no speakers found announces nothing`() {
        speakers(SpeakersUiState(loading = false))

        liveRegions().assertCountEquals(0)
    }
}
