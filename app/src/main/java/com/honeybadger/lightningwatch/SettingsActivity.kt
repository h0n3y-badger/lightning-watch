package com.honeybadger.lightningwatch

import android.os.Bundle
import android.text.format.DateFormat
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import java.util.Calendar

/** The optional extras. Every change counts at once; there is nothing to save. */
class SettingsActivity : AppCompatActivity() {

    private val units get() = Units.forLocale()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        useWholeScreen(R.layout.activity_settings)
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        bindSwitch(R.id.alertsSwitch, Prefs.KEY_ALERTS, Prefs.alertsEnabled(this))
        bindSwitch(R.id.updatesSwitch, Prefs.KEY_UPDATE_CHECK, Prefs.updateCheckEnabled(this))
        bindSwitch(R.id.quietSwitch, Prefs.KEY_QUIET_ENABLED, Prefs.quietEnabled(this), R.id.quietRow)
        bindHour(R.id.quietStart, Prefs.KEY_QUIET_START, "Quiet from") { Prefs.quietStartHour(this) }
        bindHour(R.id.quietEnd, Prefs.KEY_QUIET_END, "Quiet until") { Prefs.quietEndHour(this) }
        bindSwitch(R.id.rangeSwitch, Prefs.KEY_RANGE_ENABLED, Prefs.rangeEnabled(this), R.id.rangeRow)
        bindSlider(
            R.id.rangeSlider, R.id.rangeValue, Prefs.KEY_RANGE_KM, Prefs.rangeKm(this),
            Prefs.RANGE_MIN_KM, Prefs.RANGE_MAX_KM, Prefs.RANGE_STEP_KM
        ) { units.distance(it.toDouble()) }
        bindSlider(
            R.id.cooldownSlider, R.id.cooldownValue, Prefs.KEY_COOLDOWN_MIN, Prefs.cooldownMin(this),
            0, Prefs.COOLDOWN_MAX_MINUTES, 5
        ) { if (it == 0) "No wait" else "$it min" }
    }

    /** [row] holds more choices that only matter while the switch is on. */
    private fun bindSwitch(id: Int, key: String, initial: Boolean, row: Int? = null) {
        fun showRow(on: Boolean) { row?.let { findViewById<View>(it).visibility = if (on) View.VISIBLE else View.GONE } }
        showRow(initial)
        findViewById<MaterialSwitch>(id).apply {
            isSaveEnabled = false       // the settings file is the only truth
            isChecked = initial
            setOnCheckedChangeListener { _, on ->
                Prefs.of(context).edit().putBoolean(key, on).apply()
                showRow(on)
            }
        }
    }

    private fun bindSlider(id: Int, valueId: Int, key: String, initial: Int, min: Int, max: Int, step: Int, label: (Int) -> String) {
        val value = findViewById<TextView>(valueId)
        findViewById<Slider>(id).apply {
            isSaveEnabled = false
            valueFrom = min.toFloat()
            valueTo = max.toFloat()
            stepSize = step.toFloat()
            setLabelFormatter { label(it.toInt()) }
            this.value = (min + (initial.coerceIn(min, max) - min + step / 2) / step * step).toFloat()
            value.text = label(this.value.toInt())
            addOnChangeListener { _, v, _ ->
                value.text = label(v.toInt())
                Prefs.of(context).edit().putInt(key, v.toInt()).apply()
            }
        }
    }

    private fun bindHour(id: Int, key: String, title: String, current: () -> Int) {
        val format = DateFormat.getTimeFormat(this)
        val hours = Array(24) { h ->
            format.format(Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, 0) }.time)
        }
        val button = findViewById<Button>(id)
        fun label() {
            button.text = hours[current().coerceIn(0, 23)]
            button.contentDescription = "$title ${button.text}"
        }
        label()
        button.setOnClickListener {
            MaterialAlertDialogBuilder(this).setTitle(title)
                .setSingleChoiceItems(hours, current().coerceIn(0, 23)) { dialog, h ->
                    Prefs.of(this).edit().putInt(key, h).apply()
                    label()
                    dialog.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }
}
