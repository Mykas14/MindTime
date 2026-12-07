package org.mindtime.app

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.*
import org.mindtime.app.NativeUi.action
import org.mindtime.app.NativeUi.amberBg
import org.mindtime.app.NativeUi.amberInk
import org.mindtime.app.NativeUi.card
import org.mindtime.app.NativeUi.column
import org.mindtime.app.NativeUi.dangerBg
import org.mindtime.app.NativeUi.dangerInk
import org.mindtime.app.NativeUi.dp
import org.mindtime.app.NativeUi.duration
import org.mindtime.app.NativeUi.formatTime
import org.mindtime.app.NativeUi.green
import org.mindtime.app.NativeUi.ink
import org.mindtime.app.NativeUi.insetRoot
import org.mindtime.app.NativeUi.label
import org.mindtime.app.NativeUi.lime
import org.mindtime.app.NativeUi.line
import org.mindtime.app.NativeUi.muted
import org.mindtime.app.NativeUi.pill
import org.mindtime.app.NativeUi.row
import org.mindtime.app.NativeUi.space
import org.mindtime.app.core.*
import java.time.LocalDate
import java.time.ZoneId

class MainActivity : Activity() {
    private lateinit var repo: MindTimeRepository
    private val handler = Handler(Looper.getMainLooper())

    private var selectedDeviceId: String? = null
    private var parentLinks: List<FamilyLink> = emptyList()
    private var parentDaily: DailyUsageReport? = null
    private var parentWeekly: WeeklyReport? = null
    private var parentApps: List<InstalledAppInfo> = emptyList()
    private var parentRules: List<AppRule> = emptyList()
    private var statusMessage: String? = null
    private var lastRenderSignature: String? = null

    private fun signOut() {
        selectedDeviceId = null
        parentLinks = emptyList()
        parentDaily = null
        parentWeekly = null
        parentApps = emptyList()
        parentRules = emptyList()
        statusMessage = null
        lastRenderSignature = null
        repo.logout()
        render(force = true)
    }

    private val refreshTick = object : Runnable {
        override fun run() {
            val user = repo.currentUser
            if (user != null) {
                if (user.role == Role.STUDENT) {
                    if (!MonitorService.isAlive()) repo.refreshHistory()
                    repo.syncStudentDeviceAsync { if (currentFocus !is EditText) render() }
                } else {
                    refreshParentDataAsync()
                }
            }
            handler.postDelayed(this, 4_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = MindTimeRepository.get(this)
        render()
    }

    override fun onResume() {
        super.onResume()
        repo.refreshHistory { render() }
        handler.removeCallbacks(refreshTick)
        handler.post(refreshTick)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshTick)
        super.onPause()
    }

    private fun refreshParentDataAsync() {
        val token = repo.authToken ?: return
        val user = repo.currentUser ?: return
        if (user.role != Role.PARENT) return
        repo.runAsync {
            try {
                val c = repo.client()
                val links = c.getLinks(token)
                val target = links.find { it.deviceId == selectedDeviceId } ?: links.firstOrNull()
                var daily: DailyUsageReport? = null
                var weekly: WeeklyReport? = null
                var apps: List<InstalledAppInfo> = emptyList()
                var rules: List<AppRule> = emptyList()
                if (target != null) {
                    val today = LocalDate.now()
                    val zone = ZoneId.systemDefault()
                    daily = runCatching { c.getDailyReport(token, target.deviceId, today, zone) }.getOrNull()
                    weekly = runCatching { c.getWeeklyReport(token, target.deviceId, today, zone) }.getOrNull()
                    apps = runCatching { c.getEligibleApps(token, target.deviceId) }.getOrDefault(emptyList())
                    rules = runCatching { c.getRules(token, target.linkId) }.getOrDefault(emptyList())
                }
                handler.post {
                    parentLinks = links
                    selectedDeviceId = target?.deviceId
                    parentDaily = daily
                    parentWeekly = weekly
                    parentApps = apps
                    parentRules = rules
                    statusMessage = null
                    render()
                }
            } catch (e: Exception) {
                handler.post {
                    statusMessage = e.message ?: "Unable to reach server"
                    render()
                }
            }
        }
    }

    private fun render(force: Boolean = false) {
        val user = repo.currentUser
        if (user == null) {
            if (!force && lastRenderSignature == "AUTH") return
            lastRenderSignature = "AUTH"
            renderAuthScreen()
            return
        }
        val now = System.currentTimeMillis()
        val ctx = if (user.role == Role.PARENT) {
            DashboardContext(
                links = parentLinks,
                selectedDeviceId = selectedDeviceId,
                dailyReport = parentDaily,
                weeklyReport = parentWeekly,
                rules = parentRules,
                focusSession = null,
                permissionState = null,
                now = now
            )
        } else {
            val perms = repo.permissionState()
            DashboardContext(
                links = listOfNotNull(repo.activeLink),
                selectedDeviceId = repo.deviceId,
                dailyReport = repo.localDailyReport(LocalDate.now(), now),
                weeklyReport = repo.localWeeklyReport(LocalDate.now(), now),
                rules = repo.policyAgent.currentParentRules(),
                focusSession = repo.policyAgent.activeFocusSession,
                permissionState = perms,
                now = now
            )
        }

        val sig = buildSignature(user, ctx)
        if (!force && sig == lastRenderSignature) return
        lastRenderSignature = sig

        when (val model = user.dashboard(ctx)) {
            is DashboardModel.ParentDashboard -> renderParentDashboard(model)
            is DashboardModel.StudentDashboard -> renderStudentDashboard(model)
        }
    }

    private fun buildSignature(user: User, ctx: DashboardContext): String {
        val linksKey = ctx.links.joinToString(",") { "${it.linkId}:${it.active}" }
        val rulesKey = ctx.rules.joinToString(",") { "${it.appId}:${it.desiredState}:${it.revision}:${it.ackStatus}:${it.lastConfirmedAt}" }
        val dailyKey = ctx.dailyReport?.let { "${it.date}:${it.totalMs}:${it.lastSyncTime}:${it.perAppMs.size}" } ?: "null"
        val weeklyKey = ctx.weeklyReport?.let { "${it.totalMs}:${it.sleepEstimate.label}" } ?: "null"
        val focusKey = ctx.focusSession?.let { "${it.sessionId}:${it.remainingMs(ctx.now) / 60_000L}" } ?: "null"
        val permsKey = ctx.permissionState?.toString() ?: "null"
        return "${user.userId}|${ctx.selectedDeviceId}|$linksKey|$rulesKey|$dailyKey|$weeklyKey|$focusKey|$permsKey|$statusMessage|${repo.syncError}|${MonitorService.problem}|${repo.historyNote}"
    }

    private fun setScrollContent(root: View) {
        val prevScrollY = ((window.decorView.findViewById<View>(android.R.id.content) as? ViewGroup)
            ?.getChildAt(0) as? ScrollView)?.scrollY ?: 0
        val sv = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        setContentView(sv)
        if (prevScrollY > 0) sv.post { sv.scrollTo(0, prevScrollY) }
    }

    private fun renderAuthScreen() {
        val c = this
        var registerMode = true
        var selectedRole = Role.PARENT

        lateinit var nameInput: EditText
        lateinit var emailInput: EditText
        lateinit var passInput: EditText
        lateinit var urlInput: EditText
        lateinit var submitBtn: Button

        val root = insetRoot(c).apply {
            label("Ⅱ  MindTime", 24f, green, true)
            space(6)
            label("Family screen-time & parental controls", 14f, muted)
            space(16)

            addView(card(c) {
                label("CONNECTION MODE", 11f, muted, true)
                space(8)
                val rgMode = RadioGroup(c)
                val rbDemo = RadioButton(c).apply {
                    text = "Local Demo Mode (Single-device Parent & Student)"
                    isChecked = repo.syncMode == SyncMode.DEMO
                }
                val rbServer = RadioButton(c).apply {
                    text = "Local Sync Server (Two-device / Emulator)"
                    isChecked = repo.syncMode == SyncMode.SERVER
                }
                rgMode.addView(rbDemo); rgMode.addView(rbServer)
                addView(rgMode)
                urlInput = EditText(c).apply {
                    setText(repo.serverUrl)
                    hint = "Server URL (e.g. http://10.0.2.2:8080)"
                    visibility = if (repo.syncMode == SyncMode.SERVER) View.VISIBLE else View.GONE
                }
                addView(urlInput)
                rgMode.setOnCheckedChangeListener { _, id ->
                    val server = id == rbServer.id
                    repo.syncMode = if (server) SyncMode.SERVER else SyncMode.DEMO
                    urlInput.visibility = if (server) View.VISIBLE else View.GONE
                }
            })

            space(14)

            addView(card(c) {
                val tabs = row(c)
                val btnReg = NativeUi.button(c, "Create Account", primary = true) {}
                val btnLog = NativeUi.button(c, "Sign In", primary = false) {}
                tabs.addView(btnReg, LinearLayout.LayoutParams(0, -2, 1f))
                tabs.addView(View(c), LinearLayout.LayoutParams(dp(c, 8), 1))
                tabs.addView(btnLog, LinearLayout.LayoutParams(0, -2, 1f))
                addView(tabs)
                space(14)

                nameInput = EditText(c).apply { hint = "Display name (e.g. Mom or Alex)" }
                emailInput = EditText(c).apply {
                    hint = "Email address"
                    inputType = InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                }
                passInput = EditText(c).apply {
                    hint = "Password (min 4 chars)"
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                val roleGroup = RadioGroup(c).apply {
                    orientation = RadioGroup.HORIZONTAL
                    val rbParent = RadioButton(c).apply { text = "Parent"; isChecked = true }
                    val rbStudent = RadioButton(c).apply { text = "Student" }
                    addView(rbParent); addView(rbStudent)
                    setOnCheckedChangeListener { _, id ->
                        selectedRole = if (id == rbParent.id) Role.PARENT else Role.STUDENT
                    }
                }
                addView(nameInput)
                addView(emailInput)
                addView(passInput)
                addView(roleGroup)
                space(12)

                fun refreshModeUi() {
                    nameInput.visibility = if (registerMode) View.VISIBLE else View.GONE
                    roleGroup.visibility = if (registerMode) View.VISIBLE else View.GONE
                    submitBtn.text = if (registerMode) "Create Account" else "Sign In"
                }

                btnReg.setOnClickListener { registerMode = true; refreshModeUi() }
                btnLog.setOnClickListener { registerMode = false; refreshModeUi() }

                submitBtn = NativeUi.button(c, "Create Account", primary = true) {
                    if (repo.syncMode == SyncMode.SERVER) {
                        repo.serverUrl = urlInput.text.toString().trim()
                    }
                    val name = nameInput.text.toString().trim()
                    val email = emailInput.text.toString().trim()
                    val pass = passInput.text.toString()
                    repo.runAsync {
                        try {
                            val res = if (registerMode) {
                                repo.client().register(name, email, pass, selectedRole)
                            } else {
                                repo.client().login(email, pass)
                            }
                            repo.saveSession(res)
                            handler.post {
                                if (res.user.role == Role.PARENT) refreshParentDataAsync()
                                else repo.syncStudentDeviceAsync { render() }
                                render()
                            }
                        } catch (e: Exception) {
                            handler.post { Toast.makeText(c, e.message ?: "Authentication failed", Toast.LENGTH_LONG).show() }
                        }
                    }
                }
                addView(submitBtn, LinearLayout.LayoutParams(-1, -2))
            })
        }
        setScrollContent(root)
    }

    private fun renderParentDashboard(model: DashboardModel.ParentDashboard) {
        val c = this
        val root = insetRoot(c).apply {
            val top = row(c)
            top.addView(column(c).apply {
                label("Ⅱ  MindTime · Parent", 20f, green, true)
                label("Signed in as ${model.parentName} (${repo.syncMode.name})", 13f, muted)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            top.addView(NativeUi.button(c, "Sign Out", primary = false) {
                signOut()
            })
            addView(top)
            space(12)

            statusMessage?.let { msg ->
                addView(pill(c, msg, amberBg, amberInk))
                space(10)
            }

            // Pairing Card
            addView(card(c) {
                label("PAIR A STUDENT DEVICE", 11f, muted, true)
                space(8)
                action("Generate 10-min Pairing Code") {
                    val token = repo.authToken ?: return@action
                    repo.runAsync {
                        try {
                            val code = repo.client().createPairingCode(token)
                            handler.post { NativeUi.showPairingCodeDialog(c, code) }
                        } catch (e: Exception) {
                            handler.post { Toast.makeText(c, e.message ?: "Failed", Toast.LENGTH_SHORT).show() }
                        }
                    }
                }
            })
            space(12)

            // Linked Devices Card
            addView(card(c) {
                label("LINKED CHILD DEVICES", 11f, muted, true)
                space(8)
                if (model.activeLinks.isEmpty()) {
                    label("No child devices paired yet. Generate a code above and confirm it on the student phone.", 14f, muted)
                } else {
                    model.activeLinks.forEach { link ->
                        val isSelected = link.deviceId == model.selectedLink?.deviceId
                        val r = row(c)
                        r.addView(NativeUi.button(c, if (isSelected) "✓ ${link.deviceName}" else link.deviceName, primary = isSelected) {
                            selectedDeviceId = link.deviceId
                            refreshParentDataAsync()
                        }, LinearLayout.LayoutParams(0, -2, 1f))
                        r.addView(View(c), LinearLayout.LayoutParams(dp(c, 8), 1))
                        r.addView(NativeUi.button(c, "Unlink", primary = false, danger = true) {
                            AlertDialog.Builder(c)
                                .setTitle("Unlink ${link.deviceName}?")
                                .setMessage("Server access will be revoked immediately, pending rules cancelled, and restrictions cleared on next device sync.")
                                .setNegativeButton("Cancel", null)
                                .setPositiveButton("Unlink") { _, _ ->
                                    val token = repo.authToken ?: return@setPositiveButton
                                    repo.runAsync {
                                        runCatching { repo.client().unlinkDevice(token, link.linkId) }
                                        handler.post { refreshParentDataAsync() }
                                    }
                                }.show()
                        })
                        addView(r)
                        space(6)
                    }
                }
            })
            space(12)

            // Reports Card
            val selected = model.selectedLink
            if (selected != null) {
                addView(card(c) {
                    label("USAGE & OVERNIGHT REPORT · ${selected.deviceName}", 11f, muted, true)
                    space(8)
                    val daily = model.dailyReport
                    if (daily == null) {
                        label("Waiting for student device sync...", 14f, muted)
                    } else {
                        label("Report date: ${daily.date} · Last sync: ${formatTime(daily.lastSyncTime)}", 13f, muted)
                        space(6)
                        label("Today total: ${duration(daily.totalMs)}", 17f, ink, true)
                        space(6)
                        if (daily.perAppMs.isEmpty()) {
                            label("No app foreground usage recorded today.", 14f, muted)
                        } else {
                            daily.perAppMs.entries.sortedByDescending { it.value }.forEach { (appId, ms) ->
                                val name = parentApps.find { it.appId == appId }?.appName ?: appId
                                label("• $name: ${duration(ms)}", 14f, ink)
                            }
                        }
                    }
                    model.weeklyReport?.let { wk ->
                        space(10)
                        label("7-day total: ${duration(wk.totalMs)}", 15f, ink, true)
                        label("Overnight inactivity: ${wk.sleepEstimate.label}", 14f, muted)
                    }
                })
                space(12)

                // App Rules Card
                addView(card(c) {
                    label("APP RESTRICTIONS · ${selected.deviceName}", 11f, muted, true)
                    space(4)
                    label("Essential calling, emergency, and device settings are excluded.", 12f, muted)
                    space(10)
                    val ruleByApp = model.rules.associateBy { it.appId }
                    val allApps = (parentApps + model.rules.map { InstalledAppInfo(it.appId, it.appName) })
                        .distinctBy { it.appId }
                        .filter { ProtectedApps.isEligible(it.appId) }
                    if (allApps.isEmpty()) {
                        label("No eligible apps synced yet from ${selected.deviceName}.", 14f, muted)
                    } else {
                        allApps.take(30).forEach { app ->
                            val rule = ruleByApp[app.appId]
                            val desired = rule?.desiredState ?: RuleState.ALLOW
                            val statusText = when (rule?.ackStatus) {
                                AckStatus.APPLIED -> "Applied"
                                AckStatus.ACTION_REQUIRED -> "Action required: ${rule.ackReason ?: "check child device"}"
                                AckStatus.PENDING -> "Pending"
                                null -> "Not restricted"
                            }
                            val badgeBg = when (rule?.ackStatus) {
                                AckStatus.APPLIED -> lime
                                AckStatus.ACTION_REQUIRED -> dangerBg
                                AckStatus.PENDING -> amberBg
                                null -> line
                            }
                            val badgeFg = when (rule?.ackStatus) {
                                AckStatus.APPLIED -> green
                                AckStatus.ACTION_REQUIRED -> dangerInk
                                AckStatus.PENDING -> amberInk
                                null -> muted
                            }
                            val rowLayout = row(c)
                            val infoCol = column(c).apply {
                                label(app.appName, 15f, ink, true)
                                label("${selected.deviceName} · Desired: ${desired.name} · Confirmed: ${formatTime(rule?.lastConfirmedAt)}", 12f, muted)
                                addView(pill(c, statusText, badgeBg, badgeFg))
                            }
                            rowLayout.addView(infoCol, LinearLayout.LayoutParams(0, -2, 1f))
                            val nextState = if (desired == RuleState.BLOCK) RuleState.ALLOW else RuleState.BLOCK
                            rowLayout.addView(NativeUi.button(c, if (desired == RuleState.BLOCK) "Allow" else "Block", primary = nextState == RuleState.BLOCK) {
                                val token = repo.authToken ?: return@button
                                repo.runAsync {
                                    try {
                                        repo.client().setRule(token, selected.linkId, app.appId, app.appName, nextState)
                                        handler.post { refreshParentDataAsync() }
                                    } catch (e: Exception) {
                                        handler.post { Toast.makeText(c, e.message ?: "Failed", Toast.LENGTH_SHORT).show() }
                                    }
                                }
                            })
                            addView(rowLayout)
                            space(10)
                        }
                    }
                })
            }
        }
        setScrollContent(root)
    }

    private fun renderStudentDashboard(model: DashboardModel.StudentDashboard) {
        val c = this
        val root = insetRoot(c).apply {
            val top = row(c)
            top.addView(column(c).apply {
                label("Ⅱ  MindTime · Student", 20f, green, true)
                label("${model.studentName} · ${repo.deviceName}", 13f, muted)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            top.addView(NativeUi.button(c, "Sign Out", primary = false) {
                signOut()
            })
            addView(top)
            space(12)

            // Family Link Card
            addView(card(c) {
                label("FAMILY LINK", 11f, muted, true)
                space(6)
                if (model.activeLink != null) {
                    label("Linked to Parent: ${model.activeLink.parentName}", 15f, ink, true)
                    label("Last sync: ${formatTime(repo.lastSyncTime)}", 13f, muted)
                } else {
                    label("Enter a 6-character code from your parent to link this device:", 14f, muted)
                    val codeInput = EditText(c).apply { hint = "Pairing code (e.g. A7K9M2)" }
                    addView(codeInput)
                    space(8)
                    action("Preview & Confirm Pairing") {
                        val token = repo.authToken ?: return@action
                        val code = codeInput.text.toString().trim()
                        repo.runAsync {
                            try {
                                val preview = repo.client().previewPairingCode(token, code)
                                handler.post {
                                    NativeUi.showConfirmPairingDialog(c, preview) {
                                        repo.runAsync {
                                            try {
                                                repo.client().confirmPairing(token, code, repo.deviceId, repo.deviceName)
                                                repo.syncStudentDeviceAsync { render() }
                                            } catch (e: Exception) {
                                                handler.post { Toast.makeText(c, e.message ?: "Pairing failed", Toast.LENGTH_LONG).show() }
                                            }
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                handler.post { Toast.makeText(c, e.message ?: "Invalid code", Toast.LENGTH_LONG).show() }
                            }
                        }
                    }
                }
                repo.syncError?.let {
                    space(6)
                    label("Sync note: $it", 12f, amberInk)
                }
            })
            space(12)

            // Active Restrictions & Focus Session Card
            addView(card(c) {
                label("ACTIVE RESTRICTIONS & FOCUS SESSION", 11f, muted, true)
                space(8)
                val focus = model.focusSession
                if (focus != null) {
                    val names = focus.selectedApps.joinToString(", ") { repo.appDisplayName(it) }
                    addView(pill(c, "Focus Session active · ${duration(focus.remainingMs(System.currentTimeMillis()))} left", lime, green))
                    space(6)
                    label("Focus apps: $names", 14f, ink)
                    space(8)
                    action("End Focus Session Early", primary = false) {
                        repo.stopFocusSession(); render()
                    }
                } else {
                    action("Start Timed Focus Session") {
                        NativeUi.showFocusSessionDialog(c, repo.installedEligibleApps()) { apps, mins ->
                            repo.startFocusSession(apps, mins)
                            render()
                        }
                    }
                }
                space(10)
                if (model.activeParentRules.isEmpty()) {
                    label("No active parent app blocks.", 14f, muted)
                } else {
                    label("Blocked by Parent:", 14f, ink, true)
                    model.activeParentRules.forEach { r ->
                        label("• ${r.appName} (rev ${r.revision})", 14f, dangerInk)
                    }
                }
            })
            space(12)

            // Today's Usage & Weekly Summary Card
            addView(card(c) {
                label("MY SCREEN TIME & WEEKLY REPORT", 11f, muted, true)
                space(8)
                model.dailyReport?.let { daily ->
                    label("Report date: ${daily.date} · Today total: ${duration(daily.totalMs)}", 16f, ink, true)
                    label("Last sync: ${formatTime(daily.lastSyncTime)}", 12f, muted)
                    space(6)
                    if (daily.perAppMs.isEmpty()) {
                        label("No foreground app usage recorded today yet.", 14f, muted)
                    } else {
                        daily.perAppMs.entries.sortedByDescending { it.value }.take(12).forEach { (appId, ms) ->
                            label("• ${repo.appDisplayName(appId)}: ${duration(ms)}", 14f, ink)
                        }
                    }
                }
                model.weeklyReport?.let { wk ->
                    space(10)
                    label("7-day total: ${duration(wk.totalMs)}", 15f, ink, true)
                    label("Overnight inactivity: ${wk.sleepEstimate.label}", 14f, muted)
                }
            })
            space(12)

            // Monitoring, Warnings & Permissions Card (NFR-03)
            addView(card(c) {
                label("PERMISSIONS & WELLBEING WARNINGS", 11f, muted, true)
                space(8)
                val perms = model.permissionState
                if (perms != null) {
                    val disabled = perms.disabledFeatures()
                    if (disabled.isNotEmpty()) {
                        addView(pill(c, "Action required: ${disabled.size} feature(s) disabled", dangerBg, dangerInk))
                        space(6)
                        disabled.forEach { label("• $it", 13f, dangerInk) }
                        space(8)
                    } else {
                        addView(pill(c, "All enabled monitoring permissions active", lime, green))
                        space(8)
                    }
                    action(if (perms.usageAccess) "✓ Usage Access enabled · Review" else "1. Enable Usage Access", primary = !perms.usageAccess) {
                        NativeUi.openSettings(c, false)
                    }
                    space(8)
                    action(if (perms.enforcementAccess) "✓ App Protection connected · Review" else "2. Enable App Protection (Accessibility)", primary = !perms.enforcementAccess) {
                        NativeUi.openSettings(c, true)
                    }
                    space(8)
                }
                action("Configure Scroll, Light & Sound Warnings", primary = false) {
                    NativeUi.showWarningSettingsDialog(c, repo) { render() }
                }
                MonitorService.problem?.let {
                    space(8)
                    label(it, 13f, dangerInk)
                }
                repo.historyNote?.let {
                    space(4)
                    label(it, 13f, muted)
                }
            })
        }
        setScrollContent(root)
    }
}
