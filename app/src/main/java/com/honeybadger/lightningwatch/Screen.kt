package com.honeybadger.lightningwatch

import android.view.View
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

/**
 * Draws behind the system bars like other current apps, and keeps the content
 * clear of them and of the camera hole. The page itself scrolls under the
 * bottom bar.
 */
fun AppCompatActivity.useWholeScreen(layout: Int, onBottom: (Int) -> Unit = {}) {
    enableEdgeToEdge()
    window.attributes = window.attributes.apply {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    setContentView(layout)
    val scroll = findViewById<View>(R.id.scroll)
    ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { root, all ->
        val bars = all.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        root.updatePadding(left = bars.left, top = bars.top, right = bars.right)
        scroll.updatePadding(bottom = bars.bottom)
        onBottom(bars.bottom)
        WindowInsetsCompat.CONSUMED
    }
}
