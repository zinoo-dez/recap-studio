package studio.recap.android.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.media3.common.Effect
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.TextureOverlay
import com.google.common.collect.ImmutableList

/**
 * Renders HarfBuzz-shaped Unicode Myanmar subtitles & top-left Part Badge onto a transparent
 * full-frame ARGB_8888 Bitmap and wraps it as a Media3 `OverlayEffect` for hardware burn-in.
 */
@UnstableApi
object MyanmarOverlayRenderer {

    private val MYANMAR_DIGITS = charArrayOf('၀', '၁', '၂', '၃', '၄', '၅', '၆', '၇', '၈', '၉')

    fun toMyanmarDigits(number: Int): String = number.toString().map { ch ->
        if (ch in '0'..'9') MYANMAR_DIGITS[ch - '0'] else ch
    }.joinToString("")

    fun formatPartBadgeText(partNumber: Int, totalParts: Int): String =
        "အပိုင်း (${toMyanmarDigits(partNumber)}/${toMyanmarDigits(totalParts)})"

    /**
     * Computes bottom safe offset fraction (distance from bottom edge) so subtitles never collide
     * with TikTok/Reels/Shorts bottom UI chrome.
     */
    fun bottomSafeMarginFraction(targetWidth: Int, targetHeight: Int): Float =
        if (targetHeight > targetWidth) 0.16f else 0.08f

    fun sanitizeSubtitleText(raw: String, maxChars: Int = 180): String {
        val compact = raw.replace(Regex("\\s+"), " ").trim()
        if (compact.length <= maxChars) return compact
        return compact.take(maxChars - 1).trimEnd() + "…"
    }

    /**
     * Creates a full-frame transparent overlay bitmap containing optional Part Badge + Subtitle Box.
     * Caller MUST recycle the returned Bitmap after Media3 export completes.
     */
    fun renderOverlayBitmap(
        width: Int,
        height: Int,
        subtitleText: String,
        partNumber: Int,
        totalParts: Int,
        showPartBadge: Boolean,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(width.coerceAtLeast(2), height.coerceAtLeast(2), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val isPortrait = height > width
        val minDim = minOf(width, height).toFloat()

        // 1. Top-left Part Badge (e.g., အပိုင်း (၁/၅))
        if (showPartBadge) {
            val badgeText = formatPartBadgeText(partNumber, totalParts)
            val badgeTextSize = (minDim * 0.042f).coerceIn(22f, 44f)
            val badgePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = badgeTextSize
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            val padH = badgeTextSize * 0.65f
            val padV = badgeTextSize * 0.38f
            val textWidth = badgePaint.measureText(badgeText)
            val fm = badgePaint.fontMetrics
            val textHeight = fm.descent - fm.ascent

            val left = width * 0.045f
            val top = if (isPortrait) height * 0.075f else height * 0.055f
            val rect = RectF(left, top, left + textWidth + padH * 2f, top + textHeight + padV * 2f)
            val radius = badgeTextSize * 0.35f

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#CC0B0D10")
                style = Paint.Style.FILL
            }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#FFE11D48")
                style = Paint.Style.STROKE
                strokeWidth = (minDim * 0.004f).coerceAtLeast(2f)
            }
            canvas.drawRoundRect(rect, radius, radius, bgPaint)
            canvas.drawRoundRect(rect, radius, radius, borderPaint)
            canvas.drawText(badgeText, rect.left + padH, rect.top + padV - fm.ascent, badgePaint)
        }

        // 2. Bottom-safe Unicode Myanmar Subtitle Box
        val cleanSub = sanitizeSubtitleText(subtitleText)
        if (cleanSub.isNotEmpty()) {
            val subTextSize = (minDim * 0.045f).coerceIn(24f, 48f)
            val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = subTextSize
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            val maxBoxWidth = (width * 0.88f).toInt().coerceAtLeast(100)
            val padH = subTextSize * 0.65f
            val padV = subTextSize * 0.45f
            val textLayoutWidth = (maxBoxWidth - (padH * 2f).toInt()).coerceAtLeast(60)

            val layout = StaticLayout.Builder.obtain(cleanSub, 0, cleanSub.length, subPaint, textLayoutWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(subTextSize * 0.18f, 1.0f)
                .setIncludePad(true)
                .setMaxLines(3)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build()

            var maxLineW = 0f
            for (i in 0 until layout.lineCount) {
                maxLineW = maxOf(maxLineW, layout.getLineWidth(i))
            }
            val boxW = (maxLineW + padH * 2f).coerceAtMost(maxBoxWidth.toFloat())
            val boxH = layout.height + padV * 2f

            val bottomMargin = height * bottomSafeMarginFraction(width, height)
            val boxLeft = (width - boxW) / 2f
            val boxBottom = height - bottomMargin
            val boxTop = (boxBottom - boxH).coerceAtLeast(height * 0.25f)
            val boxRect = RectF(boxLeft, boxTop, boxLeft + boxW, boxTop + boxH)

            val boxBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#CC0B0D10")
                style = Paint.Style.FILL
            }
            val radius = subTextSize * 0.38f
            canvas.drawRoundRect(boxRect, radius, radius, boxBg)

            canvas.save()
            val textOffsetX = boxLeft + (boxW - layout.width) / 2f
            canvas.translate(textOffsetX, boxTop + padV)
            layout.draw(canvas)
            canvas.restore()
        }

        return bitmap
    }

    fun buildOverlayEffect(bitmap: Bitmap): Effect {
        val overlay: TextureOverlay = BitmapOverlay.createStaticBitmapOverlay(bitmap)
        return OverlayEffect(ImmutableList.of(overlay))
    }
}
