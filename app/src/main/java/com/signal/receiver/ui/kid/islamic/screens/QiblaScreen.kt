package com.signal.receiver.ui.kid.islamic.screens

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.signal.receiver.ui.kid.islamic.BengaliDigits
import com.signal.receiver.ui.kid.islamic.KidLocationSource
import com.signal.receiver.ui.kid.islamic.QiblaUtil
import kotlin.math.cos
import kotlin.math.sin

/**
 * Qibla tab. Live compass needle when the device has a rotation-vector
 * sensor (the common case); otherwise a graceful static bearing card.
 * Everything is wrapped defensively — a misbehaving sensor must never
 * crash the decoy app (that would be a stealth incident).
 */
@Composable
fun QiblaScreen(onBack: (() -> Unit)? = null) {
    val context = LocalContext.current

    var coords by remember { mutableStateOf<KidLocationSource.Coords?>(null) }
    var qiblaBearing by remember { mutableStateOf<Double?>(null) }
    var azimuthDeg by remember { mutableStateOf<Float?>(null) }
    var hasSensor by remember { mutableStateOf(true) }

    // Resolve location (passive fused read; Dhaka fallback inside).
    LaunchedEffect(Unit) {
        coords = KidLocationSource.resolve(context)
        qiblaBearing = coords?.let { QiblaUtil.bearingFrom(it.lat, it.lon) }
    }

    // Rotation-vector sensor -> smoothed compass azimuth.
    DisposableEffect(Unit) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (sm == null || sensor == null) {
            hasSensor = false
            onDispose { }
        } else {
            val listener = object : SensorEventListener {
                private val rot = FloatArray(9)
                private val orientation = FloatArray(3)
                override fun onSensorChanged(event: SensorEvent?) {
                    if (event == null) return
                    runCatching {
                        val rv = if (event.values.size >= 5) event.values
                        else event.values.copyOf(5)
                        SensorManager.getRotationMatrixFromVector(rot, rv)
                        // v1.23.33 (audit M-30): remap for the display's
                        // rotation — without it the qibla needle points
                        // 90°/180° off in landscape or reverse portrait.
                        @Suppress("DEPRECATION")
                        val rotation = runCatching {
                            if (android.os.Build.VERSION.SDK_INT >= 30) context.display?.rotation
                            else (context.getSystemService(Context.WINDOW_SERVICE)
                                as? android.view.WindowManager)?.defaultDisplay?.rotation
                        }.getOrNull() ?: android.view.Surface.ROTATION_0
                        val remapped = FloatArray(9)
                        val ok = when (rotation) {
                            android.view.Surface.ROTATION_90 -> SensorManager.remapCoordinateSystem(
                                rot, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, remapped
                            )
                            android.view.Surface.ROTATION_180 -> SensorManager.remapCoordinateSystem(
                                rot, SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y, remapped
                            )
                            android.view.Surface.ROTATION_270 -> SensorManager.remapCoordinateSystem(
                                rot, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, remapped
                            )
                            else -> { System.arraycopy(rot, 0, remapped, 0, 9); true }
                        }
                        if (!ok) return
                        SensorManager.getOrientation(remapped, orientation)
                        // v1.23.47 (full-project audit F-39): MAGNETIC
                        // DECLINATION. The sensor azimuth is measured from
                        // MAGNETIC north; the qibla bearing is computed
                        // against TRUE north. The gap is ~1° in Bangladesh
                        // today, but any non-BD fix can cost several degrees
                        // (10°+ in parts of the US) — the needle was
                        // systematically off by exactly that error. The
                        // correction is the standard GeomagneticField model
                        // at the resolved fix (Dhaka fallback included),
                        // applied to the raw reading BEFORE the low-pass so
                        // the smoothing averages corrected values only.
                        val declinationDeg = coords?.let {
                            runCatching {
                                android.hardware.GeomagneticField(
                                    it.lat.toFloat(),
                                    it.lon.toFloat(),
                                    0f, // altitude unknown — sea-level model is sub-0.1° here
                                    java.lang.System.currentTimeMillis(),
                                ).declination
                            }.getOrDefault(0f)
                        } ?: 0f
                        val az =
                            (Math.toDegrees(orientation[0].toDouble()) + declinationDeg).toFloat()
                        azimuthDeg?.let { prev ->
                            // Low-pass over the shortest arc to avoid jitter.
                            val d = QiblaUtil.angleDiff(prev.toDouble(), az.toDouble())
                            // v1.23.70 (audit #27): keep the accumulator
                            // NORMALIZED to [0, 360). The old running sum
                            // wandered without bound (e.g. 721.4 instead of
                            // 1.4) — visually hidden because every consumer
                            // took mod-360 of the rotation, but a Float that
                            // grows for hours loses precision until the
                            // smoothing itself starts to jitter.
                            azimuthDeg = (((prev + 0.25f * d.toFloat()) % 360f) + 360f) % 360f
                        } ?: run { azimuthDeg = az }
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            // v1.23.33 (audit L-36): SENSOR_DELAY_UI (~16 Hz for rotation
            // vector) instead of GAME (~50 Hz) — the old rate wrote Compose
            // state 3x faster than the needle could ever visibly move.
            runCatching { sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI) }
            onDispose { runCatching { sm.unregisterListener(listener) } }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(KidPalette.GreenDark),
    ) {
        KidTopBar(title = "কিবলা দিকনির্ণয়", onBack = onBack)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(16.dp))

            QiblaCompass(
                bearing = qiblaBearing,
                azimuth = azimuthDeg,
            )

            Spacer(Modifier.height(28.dp))

            val bearing = qiblaBearing
            if (bearing != null) {
                Text(
                    text = "কিবলা ${BengaliDigits.formatBearing(bearing)}° (${QiblaUtil.cardinalBn(bearing)} দিকে)",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (azimuthDeg != null) "ফোন ঘুরিয়ে কাবা চিহ্ন উপরে আনুন"
                    else "সেন্সর প্রস্তুত হচ্ছে…",
                    color = Color(0xFFA6CFC1),
                    fontSize = 12.sp,
                )
            }

            Spacer(Modifier.height(24.dp))

            if (!hasSensor) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF0E5243),
                ) {
                    Text(
                        text = "এই ফোনে কম্পাস সেন্সর নেই। উত্তর দিক থেকে " +
                            "${qiblaBearing?.let { BengaliDigits.formatBearing(it) } ?: "—"}° " +
                            "${qiblaBearing?.let { QiblaUtil.cardinalBn(it) } ?: ""} দিকে কিবলা।",
                        color = Color.White,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            Text(
                text = "📍 ${coords?.let { KidLocationSource.regionLabelBn(it.lat, it.lon) } ?: "…"}",
                color = Color(0xFF86D5B8),
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(30.dp))
        }
    }
}

/** Compass dial: fixed tick ring + rotating Kaaba needle (bearing - azimuth). */
@Composable
private fun QiblaCompass(bearing: Double?, azimuth: Float?) {
    val dial = Color(0xFF0E5243)
    val tick = Color.White.copy(alpha = 0.35f)
    val needle = Color(0xFF22C55E)
    val kaabaGold = Color(0xFFD4AF37)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatioSquare(),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            val c = Offset(size.width / 2f, size.height / 2f)

            // Dial
            drawCircle(color = dial, radius = r * 0.94f)
            drawCircle(color = tick, radius = r * 0.94f, style = Stroke(width = 6f))

            // Ticks every 30 degrees (N at top)
            for (deg in 0 until 360 step 30) {
                val rad = Math.toRadians((deg - 90).toDouble())
                val inner = r * 0.82f
                val outer = r * 0.90f
                drawLine(
                    color = tick,
                    start = Offset(
                        (c.x + inner * cos(rad)).toFloat(),
                        (c.y + inner * sin(rad)).toFloat(),
                    ),
                    end = Offset(
                        (c.x + outer * cos(rad)).toFloat(),
                        (c.y + outer * sin(rad)).toFloat(),
                    ),
                    strokeWidth = 4f,
                    cap = StrokeCap.Round,
                )
            }

            // North marker on the dial ring, rotating with the azimuth.
            val az = azimuth ?: 0f
            val northRad = Math.toRadians((-az - 90).toDouble())
            drawCircle(
                color = Color(0xFFFF6B6B),
                radius = 9f,
                center = Offset(
                    (c.x + r * 0.86f * cos(northRad)).toFloat(),
                    (c.y + r * 0.86f * sin(northRad)).toFloat(),
                ),
            )

            // Qibla needle: angle on screen = bearing - azimuth.
            val b = bearing ?: 0.0
            val needleRad = Math.toRadians((b - az - 90).toDouble())
            val tip = Offset(
                (c.x + r * 0.70f * cos(needleRad)).toFloat(),
                (c.y + r * 0.70f * sin(needleRad)).toFloat(),
            )
            drawLine(
                color = needle,
                start = c,
                end = tip,
                strokeWidth = 10f,
                cap = StrokeCap.Round,
            )
            // Kaaba square at the needle tip.
            val s = r * 0.13f
            drawRect(
                color = Color(0xFF16211C),
                topLeft = Offset(tip.x - s, tip.y - s),
                size = androidx.compose.ui.geometry.Size(s * 2, s * 2),
            )
            drawRect(
                color = kaabaGold,
                topLeft = Offset(tip.x - s, tip.y - s),
                size = androidx.compose.ui.geometry.Size(s * 2, s * 2),
                style = Stroke(width = 5f),
            )
            // Gold band
            drawLine(
                color = kaabaGold,
                start = Offset(tip.x - s, tip.y),
                end = Offset(tip.x + s, tip.y),
                strokeWidth = 5f,
            )

            // Center hub
            drawCircle(color = Color.White, radius = 14f, center = c)
            drawCircle(color = needle, radius = 8f, center = c)
        }
    }
}

private fun Modifier.aspectRatioSquare(): Modifier = this.aspectRatio(1f)
