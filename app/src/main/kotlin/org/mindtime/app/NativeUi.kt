package org.mindtime.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import org.mindtime.app.core.InstalledAppInfo
import org.mindtime.app.core.PairingCode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.ceil

/** Framework-only UI used for the offline APK, role dashboards, and blocking overlay. */
object NativeUi {
    val background = Color.rgb(247, 248, 242)
    val green = Color.rgb(34, 92, 73)
    val ink = Color.rgb(29, 49, 41)
    val muted = Color.rgb(96, 111, 100)
    val lime = Color.rgb(233, 244, 194)
    val line = Color.rgb(224, 230, 218)
    val amberBg = Color.rgb(255, 243, 214)
    val amberInk = Color.rgb(138, 86, 0)
    val dangerBg = Color.rgb(253, 232, 232)
    val dangerInk = Color.rgb(165, 29, 29)

    fun dp(c: Context, value: Int) = (value * c.resources.displayMetrics.density).toInt()

    fun shape(color: Int, radius: Float = 24f) = GradientDrawable().apply {
        setColor(color); cornerRadius = radius
    }

    fun text(c: Context, label: String, size: Float = 15f, color: Int = ink, bold: Boolean = false) = TextView(c).apply {
        text = label; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setLineSpacing(dp(c, 3).toFloat(), 1f)
    }

    fun column(c: Context) = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
    fun row(c: Context) = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    fun LinearLayout.space(height: Int) { addView(View(context), LinearLayout.LayoutParams(1, dp(context, height))) }

    fun LinearLayout.label(value: String, size: Float = 15f, color: Int = ink, bold: Boolean = false): TextView =
        text(context, value, size, color, bold).also { addView(it) }

    fun button(c: Context, label: String, primary: Boolean = true, danger: Boolean = false, click: () -> Unit) = Button(c).apply {
        text = label; isAllCaps = false; textSize = 15f
        setTextColor(when {
            danger -> dangerInk
            primary -> Color.WHITE
            else -> green
        })
        background = shape(when {
            danger -> dangerBg
            primary -> green
            else -> lime
        }, dp(c, 14).toFloat())
        minHeight = dp(c, 46)
        setPadding(dp(c, 14), dp(c, 10), dp(c, 14), dp(c, 10))
        setOnClickListener { click() }
    }

    fun LinearLayout.action(label: String, primary: Boolean = true, danger: Boolean = false, click: () -> Unit) {
        addView(button(context, label, primary, danger, click), LinearLayout.LayoutParams(-1, -2))
    }

    fun card(c: Context, block: LinearLayout.() -> Unit): LinearLayout = column(c).apply {
        background = shape(Color.WHITE, dp(c, 20).toFloat())
        setPadding(dp(c, 18), dp(c, 18), dp(c, 18), dp(c, 18))
        block()
    }

    fun pill(c: Context, label: String, bg: Int = lime, fg: Int = green): TextView =
        text(c, label, 12f, fg, true).apply {
            background = shape(bg, dp(c, 10).toFloat())
            setPadding(dp(c, 10), dp(c, 5), dp(c, 10), dp(c, 5))
        }

    fun insetRoot(c: Context, dark: Boolean = false): LinearLayout = column(c).apply {
        setBackgroundColor(if (dark) green else NativeUi.background)
        setPadding(dp(c, 20), dp(c, 20), dp(c, 20), dp(c, 28))
        setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                view.setPadding(dp(c, 20) + bars.left, dp(c, 20) + bars.top, dp(c, 20) + bars.right, dp(c, 24) + bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(dp(c, 20), dp(c, 20) + insets.systemWindowInsetTop,
                    dp(c, 20), dp(c, 24) + insets.systemWindowInsetBottom)
            }
            insets
        }
    }

    fun duration(ms: Long): String {
        val totalSeconds = ceil(ms.coerceAtLeast(0) / 1000.0).toLong()
        val mins = totalSeconds / 60
        return if (mins < 60) "${mins}m" else "${mins / 60}h ${mins % 60}m"
    }

    fun formatTime(ms: Long?): String {
        if (ms == null || ms <= 0L) return "Never"
        return Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("MMM d, HH:mm:ss"))
    }

    fun blockScreen(c: Context, appName: String, reason: String, returnHome: () -> Unit): View {
        val content = insetRoot(c, true).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            label("MINDTIME", 13f, lime, true)
            space(42)
            label("Ⅱ", 72f, lime, true)
            space(24)
            label("$appName is paused", 28f, Color.WHITE, true).gravity = Gravity.CENTER
            space(16)
            label(reason, 16f, lime, true).gravity = Gravity.CENTER
            space(24)
            label("Essential calling, emergency, and device settings remain available.", 14f, Color.WHITE).gravity = Gravity.CENTER
            space(36)
            action("Return home", primary = false, click = returnHome)
        }
        return ScrollView(c).apply {
            setBackgroundColor(green); isFillViewport = true
            addView(content, FrameLayout.LayoutParams(-1, -1))
        }
    }

    fun openSettings(activity: Activity, accessibility: Boolean) {
        val title = if (accessibility) "Allow MindTime App Protection" else "Allow Usage Tracking"
        val msg = if (accessibility)
            "MindTime uses Accessibility window events to detect the foreground app and enforce Parent rules and Focus Sessions. It never reads screen text, messages, or passwords.\n\nSelect MindTime in Accessibility settings to enable enforcement."
        else
            "MindTime reads Android usage events to measure foreground time per app and estimate overnight inactivity. Raw messages and browsing content are never collected.\n\nSelect MindTime and allow Usage Access."
        AlertDialog.Builder(activity).setTitle(title).setMessage(msg)
            .setNegativeButton("Not now", null)
            .setPositiveButton("Continue to settings") { _, _ ->
                try {
                    activity.startActivity(Intent(if (accessibility) Settings.ACTION_ACCESSIBILITY_SETTINGS else Settings.ACTION_USAGE_ACCESS_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(activity, "Open Android Settings manually.", Toast.LENGTH_LONG).show()
                }
            }.show()
    }

    fun showPairingCodeDialog(activity: Activity, code: PairingCode) {
        val expires = formatTime(code.expiresAt)
        AlertDialog.Builder(activity)
            .setTitle("Single-Use Pairing Code")
            .setMessage("Share this code with the Student device:\n\n    ${code.code}\n\nValid for 10 minutes (expires $expires). Can only be used once.")
            .setPositiveButton("Done", null)
            .show()
    }

    fun showConfirmPairingDialog(activity: Activity, preview: PairingCode, onConfirm: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle("Confirm Family Link")
            .setMessage("Parent: ${preview.parentName}\nParent ID: ${preview.parentId}\nCode: ${preview.code}\n\nConfirming allows this parent to view your daily/weekly app usage summary and manage app restrictions on this device.")
            .setNegativeButton("Decline", null)
            .setPositiveButton("Confirm Link") { _, _ -> onConfirm() }
            .show()
    }

    fun showFocusSessionDialog(
        activity: Activity,
        apps: List<InstalledAppInfo>,
        onStart: (Set<String>, Int) -> Unit
    ) {
        if (apps.isEmpty()) {
            Toast.makeText(activity, "No eligible apps found to restrict.", Toast.LENGTH_SHORT).show()
            return
        }
        val selected = mutableSetOf<String>()
        val list = column(activity).apply {
            setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 20), 0)
            label("Duration (minutes):", 14f, muted, true)
        }
        val minsInput = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("25")
        }
        list.addView(minsInput)
        list.space(10)
        list.label("Select apps to pause during this session:", 14f, muted, true)
        val scroll = ScrollView(activity).apply {
            val inner = column(activity)
            apps.take(40).forEach { app ->
                val cb = CheckBox(activity).apply {
                    text = "${app.appName} (${app.appId})"
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selected.add(app.appId) else selected.remove(app.appId)
                    }
                }
                inner.addView(cb)
            }
            addView(inner)
        }
        list.addView(scroll, LinearLayout.LayoutParams(-1, dp(activity, 260)))

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Start Focus Session")
            .setView(list)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Start Session", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val mins = minsInput.text.toString().toIntOrNull()
                if (mins == null || mins !in 1..240) {
                    minsInput.error = "Enter 1 to 240 minutes"
                } else if (selected.isEmpty()) {
                    Toast.makeText(activity, "Select at least one app.", Toast.LENGTH_SHORT).show()
                } else {
                    dialog.dismiss()
                    onStart(selected, mins)
                }
            }
        }
        dialog.show()
    }

    fun showWarningSettingsDialog(activity: Activity, repo: MindTimeRepository, onSaved: () -> Unit) {
        val body = column(activity).apply {
            setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 20), 0)
        }
        body.label("Continuous scrolling warning threshold (minutes):", 14f, muted, true)
        val scrollInput = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(repo.monitor.scrollThresholdMinutes.toString())
        }
        body.addView(scrollInput)
        body.space(10)
        val brightCheck = CheckBox(activity).apply {
            text = "Low ambient brightness warning (requires Light sensor)"
            isChecked = repo.brightnessWarningEnabled
        }
        val soundCheck = CheckBox(activity).apply {
            text = "High sound-level warning (requires Microphone; no audio stored)"
            isChecked = repo.soundWarningEnabled
        }
        body.addView(brightCheck)
        body.addView(soundCheck)

        AlertDialog.Builder(activity)
            .setTitle("Wellbeing Warnings")
            .setView(body)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val mins = (scrollInput.text.toString().toIntOrNull() ?: 20).coerceIn(1, 180)
                if (soundCheck.isChecked && activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 101)
                }
                repo.updateWarningSettings(mins, soundCheck.isChecked, brightCheck.isChecked)
                onSaved()
            }
            .show()
    }
}
