/*
 * Ratatoskr Android app
 * Copyright (C) 2026  Ratatoskr contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.xexanos.ratatoskr.ui.common

import android.graphics.Bitmap
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.request.SuccessResult
import io.github.xexanos.ratatoskr.ui.UiTestTags
import io.github.xexanos.ratatoskr.ui.theme.LocalReducedMotion
import io.github.xexanos.ratatoskr.ui.theme.RatatoskrTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * That [CoverImage] itself shows the whole cover (ux-design: cover fit). The loaded-cover goldens
 * cannot prove this: they render a stand-in image, because no loader delivers a success onto
 * their paused-clock frame (ADR 0001).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CoverImageFitTest {

    @get:Rule
    val compose = createComposeRule()

    private val art = Color.Red
    private var band = Color.Unspecified

    private fun renderCover(widthPx: Int, heightPx: Int): PixelMap {
        val cover = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(art.toArgb()) }
            .asImage()
        val loader = ImageLoader.Builder(RuntimeEnvironment.getApplication())
            .components {
                add(Interceptor { chain -> SuccessResult(cover, chain.request, DataSource.MEMORY) })
            }
            .build()
        compose.setContent {
            RatatoskrTheme {
                band = MaterialTheme.colorScheme.secondaryContainer
                CompositionLocalProvider(
                    LocalCoverImageLoader provides loader,
                    // No crossfade, so the first loaded frame is the final one.
                    LocalReducedMotion provides true,
                ) {
                    CoverImage(
                        coverUrl = "https://server.example/v2/library/items/i1/cover",
                        modifier = Modifier.size(260.dp).testTag("cover"),
                    )
                }
            }
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(UiTestTags.COVER_LOADING).fetchSemanticsNodes().isEmpty()
        }
        return compose.onNodeWithTag("cover").captureToImage().toPixelMap()
    }

    @Test
    fun `a portrait cover is shown whole, with tonal bands to its sides`() {
        val tile = renderCover(widthPx = 400, heightPx = 600)

        // Two thirds of the tile's width is artwork, so a sixth on either side is band.
        val middle = tile.height / 2
        assertEquals(band, tile[tile.width / 12, middle])
        assertEquals(art, tile[tile.width / 4, middle])
        assertEquals(art, tile[tile.width * 3 / 4, middle])
        assertEquals(band, tile[tile.width * 11 / 12, middle])
        assertEquals(art, tile[tile.width / 2, 1])
        assertEquals(art, tile[tile.width / 2, tile.height - 2])
    }

    @Test
    fun `a landscape cover is shown whole, with tonal bands above and below`() {
        val tile = renderCover(widthPx = 600, heightPx = 400)

        val center = tile.width / 2
        assertEquals(band, tile[center, tile.height / 12])
        assertEquals(art, tile[center, tile.height / 4])
        assertEquals(band, tile[center, tile.height * 11 / 12])
        assertEquals(art, tile[1, tile.height / 2])
        assertEquals(art, tile[tile.width - 2, tile.height / 2])
    }

    @Test
    fun `a square cover fills the tile edge to edge`() {
        val tile = renderCover(widthPx = 600, heightPx = 600)

        assertEquals(art, tile[1, tile.height / 2])
        assertEquals(art, tile[tile.width - 2, tile.height / 2])
        assertEquals(art, tile[tile.width / 2, 1])
        assertEquals(art, tile[tile.width / 2, tile.height - 2])
    }
}
