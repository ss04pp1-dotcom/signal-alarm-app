package com.signal.receiver.ui.kid

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke

/**
 * Pixel-accurate vector artwork matching the reference image.
 * Renders the dusk sky, sunset glow, silhouette mosque, minarets, glowing crescent moon, and foliage.
 */
@Composable
fun MosqueSunsetHeaderArt(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // 1. Sky Gradient: Deep emerald twilight at top, fading to warm golden sunset horizon
        val skyGradient = Brush.verticalGradient(
            colors = listOf(
                Color(0xFF062D24),
                Color(0xFF093E32),
                Color(0xFF0E5243),
                Color(0xFF246B56),
                Color(0xFF7A6B43),
                Color(0xFFBA8F56),
                Color(0xFFDFB678)
            ),
            startY = 0f,
            endY = h
        )
        drawRect(brush = skyGradient)

        // 2. Warm golden sunset glow behind the mosque (lower right)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color(0xFFFFD580).copy(alpha = 0.55f), Color(0x00FFD580)),
                center = Offset(w * 0.72f, h * 0.85f),
                radius = w * 0.45f
            ),
            center = Offset(w * 0.72f, h * 0.85f),
            radius = w * 0.45f
        )

        // 3. Glowing Crescent Moon (হিলাল) in the upper-middle sky
        val moonCenter = Offset(w * 0.635f, h * 0.32f)
        val moonRadius = 14f

        // Moon subtle outer glow
        drawCircle(
            color = Color(0xFFFFF7D6).copy(alpha = 0.25f),
            center = moonCenter,
            radius = moonRadius * 2.2f
        )
        // Draw crescent shape
        val moonPath = Path().apply {
            moveTo(moonCenter.x + moonRadius * 0.3f, moonCenter.y - moonRadius)
            cubicTo(
                moonCenter.x - moonRadius * 1.1f, moonCenter.y - moonRadius * 0.5f,
                moonCenter.x - moonRadius * 1.1f, moonCenter.y + moonRadius * 0.5f,
                moonCenter.x + moonRadius * 0.3f, moonCenter.y + moonRadius
            )
            cubicTo(
                moonCenter.x - moonRadius * 0.4f, moonCenter.y + moonRadius * 0.4f,
                moonCenter.x - moonRadius * 0.4f, moonCenter.y - moonRadius * 0.4f,
                moonCenter.x + moonRadius * 0.3f, moonCenter.y - moonRadius
            )
            close()
        }
        drawPath(moonPath, color = Color(0xFFFFF9E6))

        // 4. Mosque Silhouette (Minarets, Grand Domes, spires)
        val mosqueColor = Color(0xFF062820).copy(alpha = 0.92f)

        // Tall Minaret on Left of mosque (around x = 0.57)
        drawMinaret(mosqueColor, w * 0.57f, h * 0.95f, w * 0.024f, h * 0.60f)

        // Grand Central Dome (around x = 0.69)
        drawDome(mosqueColor, w * 0.69f, h * 0.95f, w * 0.16f, h * 0.38f)

        // Flanking Minaret (around x = 0.75)
        drawMinaret(mosqueColor, w * 0.75f, h * 0.95f, w * 0.022f, h * 0.66f)

        // Far Right Minaret (around x = 0.80)
        drawMinaret(mosqueColor, w * 0.80f, h * 0.95f, w * 0.020f, h * 0.52f)

        // Small Secondary Dome (around x = 0.61)
        drawDome(mosqueColor, w * 0.61f, h * 0.95f, w * 0.09f, h * 0.24f)

        // Mosque building base fill
        val basePath = Path().apply {
            moveTo(w * 0.50f, h)
            lineTo(w * 0.50f, h * 0.84f)
            lineTo(w * 0.88f, h * 0.84f)
            lineTo(w, h * 0.88f)
            lineTo(w, h)
            close()
        }
        drawPath(basePath, color = mosqueColor)

        // 5. Hanging Foliage/Leaves from Top-Right Corner
        drawHangingLeaves(w, h)
    }
}

private fun DrawScope.drawMinaret(color: Color, x: Float, baseY: Float, width: Float, height: Float) {
    val topY = baseY - height
    val halfW = width / 2f

    // Minaret Shaft
    drawRect(
        color = color,
        topLeft = Offset(x - halfW, topY + height * 0.15f),
        size = Size(width, height * 0.85f)
    )

    // Balconies
    drawRect(
        color = color,
        topLeft = Offset(x - halfW * 1.5f, topY + height * 0.35f),
        size = Size(width * 1.5f, height * 0.035f)
    )
    drawRect(
        color = color,
        topLeft = Offset(x - halfW * 1.4f, topY + height * 0.60f),
        size = Size(width * 1.4f, height * 0.03f)
    )

    // Minaret Dome / Cap
    val capPath = Path().apply {
        moveTo(x - halfW, topY + height * 0.15f)
        cubicTo(
            x - halfW, topY + height * 0.05f,
            x - halfW * 0.2f, topY + height * 0.02f,
            x, topY
        )
        cubicTo(
            x + halfW * 0.2f, topY + height * 0.02f,
            x + halfW, topY + height * 0.05f,
            x + halfW, topY + height * 0.15f
        )
        close()
    }
    drawPath(capPath, color = color)

    // Spire + Crescent on Minaret top
    drawLine(
        color = color,
        start = Offset(x, topY),
        end = Offset(x, topY - height * 0.06f),
        strokeWidth = 2f
    )
    drawCircle(
        color = color,
        center = Offset(x, topY - height * 0.065f),
        radius = 2.5f
    )
}

private fun DrawScope.drawDome(color: Color, centerX: Float, baseY: Float, domeWidth: Float, domeHeight: Float) {
    val halfW = domeWidth / 2f
    val topY = baseY - domeHeight

    val domePath = Path().apply {
        moveTo(centerX - halfW, baseY)
        lineTo(centerX - halfW, baseY - domeHeight * 0.45f)
        cubicTo(
            centerX - halfW, topY + domeHeight * 0.15f,
            centerX - halfW * 0.2f, topY + domeHeight * 0.03f,
            centerX, topY
        )
        cubicTo(
            centerX + halfW * 0.2f, topY + domeHeight * 0.03f,
            centerX + halfW, topY + domeHeight * 0.15f,
            centerX + halfW, baseY - domeHeight * 0.45f
        )
        lineTo(centerX + halfW, baseY)
        close()
    }
    drawPath(domePath, color = color)

    // Spire
    drawLine(
        color = color,
        start = Offset(centerX, topY),
        end = Offset(centerX, topY - domeHeight * 0.12f),
        strokeWidth = 3f
    )
    drawCircle(
        color = color,
        center = Offset(centerX, topY - domeHeight * 0.13f),
        radius = 4f
    )
}

private fun DrawScope.drawHangingLeaves(w: Float, h: Float) {
    val leafColor = Color(0xFF042118).copy(alpha = 0.88f)
    val highlightColor = Color(0xFF0B4636).copy(alpha = 0.75f)

    // Branch 1
    val branch1 = Path().apply {
        moveTo(w, 0f)
        cubicTo(w * 0.92f, h * 0.06f, w * 0.85f, h * 0.08f, w * 0.78f, h * 0.11f)
    }
    drawPath(branch1, color = leafColor, style = Stroke(width = 2.5f, cap = StrokeCap.Round))

    // Leaves on Branch 1
    val leafPositions = listOf(
        Triple(w * 0.95f, h * 0.04f, 25f),
        Triple(w * 0.90f, h * 0.07f, 30f),
        Triple(w * 0.84f, h * 0.09f, 24f),
        Triple(w * 0.87f, h * 0.12f, 20f),
        Triple(w * 0.79f, h * 0.11f, 18f),
        Triple(w * 0.82f, h * 0.15f, 22f),
        Triple(w * 0.76f, h * 0.13f, 16f),
        Triple(w * 0.93f, h * 0.12f, 26f),
        Triple(w * 0.98f, h * 0.18f, 28f),
        Triple(w * 0.88f, h * 0.20f, 22f)
    )

    for ((lx, ly, lSize) in leafPositions) {
        val leaf = Path().apply {
            moveTo(lx, ly)
            cubicTo(lx - lSize * 0.4f, ly + lSize * 0.5f, lx - lSize * 0.1f, ly + lSize, lx, ly + lSize * 1.2f)
            cubicTo(lx + lSize * 0.1f, ly + lSize, lx + lSize * 0.4f, ly + lSize * 0.5f, lx, ly)
            close()
        }
        drawPath(leaf, color = leafColor)
        drawPath(leaf, color = highlightColor, style = Stroke(width = 1f))
    }
}

/**
 * Renders the Quran on carved wooden rehal stand for the Daily Ayah card.
 */
@Composable
fun QuranRehalArt(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height

        // Warm ambient light glow
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color(0xFFFFEDD5).copy(alpha = 0.85f), Color(0x00FFEDD5)),
                center = Offset(w * 0.55f, h * 0.45f),
                radius = w * 0.55f
            ),
            center = Offset(w * 0.55f, h * 0.45f),
            radius = w * 0.55f
        )

        val rehalWoodColor = Color(0xFF6B4226)
        val rehalDarkWood = Color(0xFF4A2D18)
        val paperCream = Color(0xFFFFFBF0)
        val pageGold = Color(0xFFD4AF37)
        val pageTextLines = Color(0xFFB39255).copy(alpha = 0.6f)

        // 1. Carved Wooden Rehal (X-shaped book stand)
        // Left Leg
        val leftLeg = Path().apply {
            moveTo(w * 0.20f, h * 0.88f)
            lineTo(w * 0.45f, h * 0.55f)
            lineTo(w * 0.52f, h * 0.58f)
            lineTo(w * 0.26f, h * 0.92f)
            close()
        }
        drawPath(leftLeg, color = rehalWoodColor)

        // Right Leg
        val rightLeg = Path().apply {
            moveTo(w * 0.82f, h * 0.88f)
            lineTo(w * 0.48f, h * 0.52f)
            lineTo(w * 0.55f, h * 0.49f)
            lineTo(w * 0.88f, h * 0.85f)
            close()
        }
        drawPath(rightLeg, color = rehalDarkWood)

        // 2. Open Quran Book Pages
        // Left Page
        val leftPage = Path().apply {
            moveTo(w * 0.50f, h * 0.42f)
            cubicTo(w * 0.38f, h * 0.38f, w * 0.25f, h * 0.40f, w * 0.16f, h * 0.48f)
            lineTo(w * 0.20f, h * 0.68f)
            cubicTo(w * 0.30f, h * 0.62f, w * 0.40f, h * 0.60f, w * 0.50f, h * 0.64f)
            close()
        }
        drawPath(leftPage, color = paperCream)
        drawPath(leftPage, color = pageGold, style = Stroke(width = 1.5f))

        // Right Page
        val rightPage = Path().apply {
            moveTo(w * 0.50f, h * 0.42f)
            cubicTo(w * 0.62f, h * 0.38f, w * 0.75f, h * 0.40f, w * 0.84f, h * 0.48f)
            lineTo(w * 0.80f, h * 0.68f)
            cubicTo(w * 0.70f, h * 0.62f, w * 0.60f, h * 0.60f, w * 0.50f, h * 0.64f)
            close()
        }
        drawPath(rightPage, color = paperCream)
        drawPath(rightPage, color = pageGold, style = Stroke(width = 1.5f))

        // Center spine shadow
        drawLine(
            color = Color(0xFFCCA663),
            start = Offset(w * 0.50f, h * 0.42f),
            end = Offset(w * 0.50f, h * 0.64f),
            strokeWidth = 2.5f
        )

        // Quran text lines representation on left page
        drawLine(pageTextLines, Offset(w * 0.24f, h * 0.49f), Offset(w * 0.44f, h * 0.46f), strokeWidth = 1.5f)
        drawLine(pageTextLines, Offset(w * 0.24f, h * 0.53f), Offset(w * 0.45f, h * 0.50f), strokeWidth = 1.5f)
        drawLine(pageTextLines, Offset(w * 0.25f, h * 0.57f), Offset(w * 0.46f, h * 0.54f), strokeWidth = 1.5f)
        drawLine(pageTextLines, Offset(w * 0.26f, h * 0.61f), Offset(w * 0.47f, h * 0.58f), strokeWidth = 1.5f)

        // Quran text lines on right page
        drawLine(pageTextLines, Offset(w * 0.56f, h * 0.46f), Offset(w * 0.76f, h * 0.49f), strokeWidth = 1.5f)
        drawLine(pageTextLines, Offset(w * 0.55f, h * 0.50f), Offset(w * 0.76f, h * 0.53f), strokeWidth = 1.5f)
        drawLine(pageTextLines, Offset(w * 0.54f, h * 0.54f), Offset(w * 0.75f, h * 0.57f), strokeWidth = 1.5f)
        drawLine(pageTextLines, Offset(w * 0.53f, h * 0.58f), Offset(w * 0.74f, h * 0.61f), strokeWidth = 1.5f)

        // Delicate green leaves behind the book (top right corner of rehal)
        val leafGreen = Color(0xFF2C684F).copy(alpha = 0.8f)
        drawCircle(leafGreen, center = Offset(w * 0.82f, h * 0.32f), radius = 6f)
        drawCircle(leafGreen, center = Offset(w * 0.88f, h * 0.28f), radius = 8f)
        drawCircle(leafGreen, center = Offset(w * 0.78f, h * 0.24f), radius = 7f)
    }
}

/**
 * Subtle faint mosque watermark for the Today's Hadith card background.
 */
@Composable
fun MosqueWatermarkArt(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val tint = Color(0xFF136F52).copy(alpha = 0.08f)

        // Grand Dome
        val domePath = Path().apply {
            moveTo(w * 0.72f, h)
            cubicTo(w * 0.72f, h * 0.35f, w * 0.88f, h * 0.35f, w * 0.88f, h)
            close()
        }
        drawPath(domePath, color = tint)

        // Minaret
        drawRect(
            color = tint,
            topLeft = Offset(w * 0.90f, h * 0.20f),
            size = Size(w * 0.035f, h * 0.80f)
        )
        val minaretCap = Path().apply {
            moveTo(w * 0.90f, h * 0.20f)
            lineTo(w * 0.9175f, h * 0.12f)
            lineTo(w * 0.935f, h * 0.20f)
            close()
        }
        drawPath(minaretCap, color = tint)

        // Left Minaret
        drawRect(
            color = tint,
            topLeft = Offset(w * 0.66f, h * 0.30f),
            size = Size(w * 0.03f, h * 0.70f)
        )
    }
}
