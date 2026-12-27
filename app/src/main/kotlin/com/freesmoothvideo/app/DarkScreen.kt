package com.freesmoothvideo.app

import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge

/** Fills the screen. All screens are dark, so the clock and battery stay white in light mode too. */
internal fun ComponentActivity.fillDarkScreen() {
    val clear = SystemBarStyle.dark(Color.TRANSPARENT)
    enableEdgeToEdge(clear, clear)
}
