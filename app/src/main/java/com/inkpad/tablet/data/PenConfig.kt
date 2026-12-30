package com.inkpad.tablet.data

import android.graphics.Color

/**
 * Full per-brush configuration persisted in SharedPreferences so every pen tool
 * remembers its own color, thickness, opacity, pressure curve, nib angle, flatness,
 * and fountain ink-flow/swell physics — just like a pro tablet note app.
 */
data class PenConfig(
    val colorArgb: Int,
    val sizePx: Float,
    val opacity: Float = 1.0f,           // 0.15 .. 1.0
    val pressureSensitivity: Float = 0.72f, // 0.0 .. 1.0
    val nibAngleDeg: Float = 38f,        // 0 .. 90 (Calligraphy & Fountain chisel)
    val nibFlatness: Float = 0.45f,      // 0.0 (round) .. 1.0 (flat chisel)
    val inkFlowSwell: Float = 0.65f,     // 0.0 (crisp dry) .. 1.0 (wet pooling)
    val velocitySensitivity: Float = 0.60f, // 0.0 .. 1.0
    val tipTaper: Boolean = true
) {
    fun effectiveColorArgb(): Int {
        val a = (opacity.coerceIn(0.10f, 1.0f) * 255f).toInt()
        return (colorArgb and 0x00FFFFFF) or (a shl 24)
    }

    companion object {
        fun defaultFor(kind: BrushKind): PenConfig = when (kind) {
            BrushKind.BALLPOINT -> PenConfig(
                colorArgb = Color.parseColor("#F4F4F5"),
                sizePx = 5.5f,
                opacity = 1.0f,
                pressureSensitivity = 0.30f,
                nibAngleDeg = 0f,
                nibFlatness = 0.0f,
                inkFlowSwell = 0.0f,
                velocitySensitivity = 0.10f,
                tipTaper = false
            )
            BrushKind.FOUNTAIN -> PenConfig(
                colorArgb = Color.parseColor("#F4F4F5"),
                sizePx = 7.5f,
                opacity = 1.0f,
                pressureSensitivity = 0.85f,
                nibAngleDeg = 35f,
                nibFlatness = 0.35f,
                inkFlowSwell = 0.78f,
                velocitySensitivity = 0.72f,
                tipTaper = true
            )
            BrushKind.CALLIGRAPHY -> PenConfig(
                colorArgb = Color.parseColor("#60A5FA"),
                sizePx = 12f,
                opacity = 1.0f,
                pressureSensitivity = 0.70f,
                nibAngleDeg = 42f,
                nibFlatness = 0.92f,
                inkFlowSwell = 0.35f,
                velocitySensitivity = 0.35f,
                tipTaper = true
            )
            BrushKind.HIGHLIGHTER -> PenConfig(
                colorArgb = Color.parseColor("#FBBF24"),
                sizePx = 28f,
                opacity = 0.34f,
                pressureSensitivity = 0.08f,
                nibAngleDeg = 0f,
                nibFlatness = 0.80f,
                inkFlowSwell = 0.0f,
                velocitySensitivity = 0.0f,
                tipTaper = false
            )
        }
    }
}

/**
 * Curated paper backgrounds (from pure #000000 AMOLED to warm cream/white paper).
 */
enum class PaperTheme(
    val id: Int,
    val label: String,
    val voidColor: Int,
    val pageColor: Int,
    val borderColor: Int,
    val lineColor: Int,
    val dotColor: Int,
    val marginColor: Int,
    val isDark: Boolean
) {
    AMOLED(
        0, "AMOLED",
        Color.parseColor("#000000"),
        Color.parseColor("#0A0A0D"),
        Color.parseColor("#30FFFFFF"),
        Color.parseColor("#24FFFFFF"),
        Color.parseColor("#38FFFFFF"),
        Color.parseColor("#55F87171"),
        true
    ),
    CHARCOAL(
        1, "Charcoal",
        Color.parseColor("#090A0D"),
        Color.parseColor("#16181E"),
        Color.parseColor("#38FFFFFF"),
        Color.parseColor("#26FFFFFF"),
        Color.parseColor("#3DFFFFFF"),
        Color.parseColor("#60F87171"),
        true
    ),
    SLATE(
        2, "Slate",
        Color.parseColor("#0F1218"),
        Color.parseColor("#1E2530"),
        Color.parseColor("#40FFFFFF"),
        Color.parseColor("#2CFFFFFF"),
        Color.parseColor("#44FFFFFF"),
        Color.parseColor("#66FB7185"),
        true
    ),
    CREAM(
        3, "Cream",
        Color.parseColor("#161513"),
        Color.parseColor("#FAF4E6"),
        Color.parseColor("#33000000"),
        Color.parseColor("#24594A32"),
        Color.parseColor("#42594A32"),
        Color.parseColor("#70DC2626"),
        false
    ),
    WHITE(
        4, "Paper",
        Color.parseColor("#141518"),
        Color.parseColor("#FFFFFF"),
        Color.parseColor("#2E000000"),
        Color.parseColor("#1E1E293B"),
        Color.parseColor("#3A1E293B"),
        Color.parseColor("#66DC2626"),
        false
    );

    companion object {
        fun fromId(id: Int): PaperTheme = entries.firstOrNull { it.id == id } ?: AMOLED
    }
}
