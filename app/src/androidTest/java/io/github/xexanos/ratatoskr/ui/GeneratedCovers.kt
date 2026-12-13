/*
 * Ratatoskr Android app
 * Copyright (C) 2026  Ratatoskr contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.xexanos.ratatoskr.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.ByteArrayOutputStream

/**
 * Plain book covers drawn at runtime for the store screenshots: a cloth-binding colour field with
 * an inset frame, the title and the author. Generated rather than checked in, so the screenshots
 * show distinct covers without carrying any cover artwork (or its licence) in the repo.
 *
 * Square, like the tiles that show them, and large enough for the 260 dp now-playing artwork to
 * stay sharp. [background] should be dark enough for the light ink.
 */
object GeneratedCovers {

    private const val SIZE = 720
    private const val MARGIN = 40f
    private const val TEXT_INSET = 96
    private const val INK = 0xFFF3EBDA.toInt()

    fun png(title: String, author: String, background: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(background)

        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = INK
        }
        line.strokeWidth = 5f
        canvas.drawRect(MARGIN, MARGIN, SIZE - MARGIN, SIZE - MARGIN, line)
        val inner = MARGIN + 14f
        line.strokeWidth = 2f
        canvas.drawRect(inner, inner, SIZE - inner, SIZE - inner, line)

        val textWidth = SIZE - 2 * TEXT_INSET
        val titleLayout = centered(title, textWidth, sizePx = 84f, bold = true)
        val authorLayout = centered(author, textWidth, sizePx = 40f, bold = false)

        // Title in the optical centre (slightly above the middle), author near the foot.
        canvas.save()
        canvas.translate(TEXT_INSET.toFloat(), SIZE * 0.44f - titleLayout.height / 2f)
        titleLayout.draw(canvas)
        canvas.restore()

        val ruleY = SIZE * 0.44f + titleLayout.height / 2f + 36f
        line.strokeWidth = 3f
        canvas.drawLine(SIZE / 2f - 60f, ruleY, SIZE / 2f + 60f, ruleY, line)

        canvas.save()
        canvas.translate(TEXT_INSET.toFloat(), SIZE - MARGIN - 96f - authorLayout.height / 2f)
        authorLayout.draw(canvas)
        canvas.restore()

        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }

    // Shrinks the text until its longest word fits on one line, so a long single word
    // ("Frankenstein") is never broken mid-word.
    private fun centered(text: String, width: Int, sizePx: Float, bold: Boolean): StaticLayout {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK
            textSize = sizePx
            typeface = Typeface.create(Typeface.SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
        }
        val words = text.split(' ')
        while (words.any { paint.measureText(it) > width }) paint.textSize -= 2f
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.05f)
            .build()
    }
}
