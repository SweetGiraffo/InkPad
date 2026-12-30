package com.inkpad.tablet.input

import android.app.Activity
import android.os.Build
import android.view.Display
import android.view.Surface
import android.view.WindowManager

/**
 * Forces the highest supported display refresh rate (144Hz on Moto Pad 60 Pro)
 * while the ink canvas is active, preventing ZUI/Android from dropping to 60/90Hz.
 */
object DisplayRefreshController {

    fun lockMaxRefreshRate(activity: Activity): Float {
        val display: Display = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay
        }) ?: return 60f

        val currentMode = display.mode
        val matchingResolutionModes = display.supportedModes.filter {
            it.physicalWidth == currentMode.physicalWidth &&
                it.physicalHeight == currentMode.physicalHeight
        }
        val bestMode = (matchingResolutionModes.ifEmpty { display.supportedModes.toList() })
            .maxByOrNull { it.refreshRate } ?: currentMode

        val params: WindowManager.LayoutParams = activity.window.attributes
        params.preferredDisplayModeId = bestMode.modeId
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.preferredRefreshRate = bestMode.refreshRate
        }
        activity.window.attributes = params
        return bestMode.refreshRate
    }

    fun applySurfaceFrameRate(surface: Surface?, targetHz: Float = 144f) {
        if (surface == null || !surface.isValid) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                surface.setFrameRate(
                    targetHz,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
                )
            } catch (_: Exception) {
                // Fallback gracefully on devices that restrict fixed-source hints
            }
        }
    }
}
