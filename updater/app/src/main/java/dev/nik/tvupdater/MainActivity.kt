package dev.nik.tvupdater

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** TV Updater's only screen: what it did, and "Check now" (the first press asks the TV to allow its ADB link). */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var button: Button

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        UpdateJob.schedule(this)
        val pad = (32 * resources.displayMetrics.density).toInt()
        val title = TextView(this).apply {
            text = "TV Updater ${BuildConfig.VERSION_NAME}"
            textSize = 26f; setTextColor(Color.WHITE)
        }
        val help = TextView(this).apply {
            text = "Keeps couch-tv up to date from GitHub on its own: checks every 6 hours, or within about 20 to 30 minutes " +
                "after \"Update TVs now\" is run on GitHub. Updates keep your couch-tv settings."
            textSize = 16f; setTextColor(Color.LTGRAY); setPadding(0, pad / 3, 0, pad / 2)
        }
        button = Button(this).apply {
            text = "Check now"
            textSize = 18f
            setOnClickListener { checkNow() }
        }
        status = TextView(this).apply { textSize = 15f; setTextColor(Color.WHITE); typeface = android.graphics.Typeface.MONOSPACE }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad * 2, pad, pad * 2, pad)   // inside the TV's safe area
            setBackgroundColor(Color.rgb(18, 20, 26))
            addView(title); addView(help)
            addView(button, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.START })
            addView(ScrollView(this@MainActivity).apply { addView(status) }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = pad / 2 })
        }
        setContentView(col)
        button.requestFocus()
        show()
    }

    private fun show() {
        val note = if (android.os.Build.VERSION.SDK_INT >= 26 && Updater.prefs(this).getBoolean("adb_blocked", false) && !ConfirmService.enabled(this))
            "This Fire TV blocks silent installs. To update on its own, switch on Settings > Accessibility > TV Updater (it only presses Install for its own couch-tv updates).\n\n" else ""
        status.text = note + (Updater.prefs(this).getString("log", "")?.ifEmpty { "Nothing checked yet." } ?: "")
    }

    private fun checkNow() {
        button.isEnabled = false
        status.text = "Checking… If the TV asks \"Allow USB debugging?\", tick Always allow and press OK.\n\n" + status.text
        Thread {
            runCatching { Updater.run(applicationContext, true) }
            main.post { button.isEnabled = true; show(); button.requestFocus() }
        }.start()
    }
}
