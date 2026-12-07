package org.mindtime.app

import android.Manifest
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.telecom.TelecomManager
import org.mindtime.app.core.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors

enum class SyncMode { DEMO, SERVER }

class MindTimeRepository private constructor(private val context: Context) {
    companion object {
        @Volatile private var instance: MindTimeRepository? = null
        fun get(context: Context): MindTimeRepository = instance ?: synchronized(this) {
            instance ?: MindTimeRepository(context.applicationContext).also { instance = it }
        }
    }

    private val prefs = context.getSharedPreferences("mindtime_data", Context.MODE_PRIVATE)
    private val secure = SecureStore(context)
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private val demoClient = LocalDemoClient(context)
    private var livePerApp = decodePerApp(prefs.getString("livePerApp", null))
    private var historyPerApp = decodePerApp(prefs.getString("historyPerApp", null))
    private var coveredSpans = decodeSpans(prefs.getString("coveredSpans", null))
    private var allActivitySpans = decodeSpans(prefs.getString("allActivitySpans", null))

    @Volatile var foregroundFromHistory: String? = null
        private set
    @Volatile var queryFailed: Boolean = false
        private set
    @Volatile var historyNote: String? = null
        private set
    @Volatile var lastSyncTime: Long = prefs.getLong("lastSyncTime", 0L)
        private set
    @Volatile var syncError: String? = null
        private set
    @Volatile var activeLink: FamilyLink? = null
        private set

    val monitor = Monitor(
        scrollThresholdMinutes = prefs.getInt("scrollThresholdMin", 20),
        maxAmbientLux = prefs.getFloat("maxAmbientLux", 15f),
        maxSoundDb = prefs.getFloat("maxSoundDb", 75f).toDouble()
    )

    val deviceId: String = prefs.getString("deviceId", null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString("deviceId", it).apply()
    }
    val deviceName: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android Device" }

    var syncMode: SyncMode
        get() = runCatching { SyncMode.valueOf(prefs.getString("syncMode", SyncMode.DEMO.name)!!) }.getOrDefault(SyncMode.DEMO)
        set(value) { prefs.edit().putString("syncMode", value.name).apply() }

    var serverUrl: String
        get() = secure.getString("serverUrl") ?: "http://10.0.2.2:8080"
        set(value) { secure.putString("serverUrl", value) }

    var authToken: String?
        get() = secure.getString("authToken")
        private set(value) { secure.putString("authToken", value) }

    @Volatile var currentUser: User? = loadSavedUser()
        private set

    var soundWarningEnabled: Boolean
        get() = prefs.getBoolean("soundWarningEnabled", false)
        set(value) { prefs.edit().putBoolean("soundWarningEnabled", value).apply() }

    var brightnessWarningEnabled: Boolean
        get() = prefs.getBoolean("brightnessWarningEnabled", false)
        set(value) { prefs.edit().putBoolean("brightnessWarningEnabled", value).apply() }

    private val enforcer = object : PolicyEnforcer {
        override fun hasEnforcementCapability(): Boolean =
            MonitorService.isAlive() && !MonitorService.interrupted

        override fun capabilityFailureReason(): String? = when {
            MonitorService.interrupted -> "MindTime Accessibility service was interrupted. Re-enable it in Android Settings."
            !MonitorService.isAlive() -> "App protection permission missing. Enable MindTime in Accessibility settings."
            else -> null
        }

        override fun onEffectiveBlocksChanged(blockedApps: Map<String, String>) {
            // MonitorService evaluates PolicyAgent on every tick and window event.
        }
    }

    val policyAgent = PolicyAgent(enforcer).apply {
        prefs.getString("policyAgentState", null)?.let { restoreFromJson(it) }
    }

    private var loadingHistory = false
    private var syncingRemote = false
    private var lastUsagePersistAt = 0L
    private val appNameCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun client(): MindTimeClient = when (syncMode) {
        SyncMode.DEMO -> demoClient
        SyncMode.SERVER -> HttpMindTimeClient(serverUrl)
    }

    private fun loadSavedUser(): User? {
        val raw = secure.getString("currentUser") ?: return null
        return runCatching {
            val m = MiniJson.parseObject(raw)
            when (Role.valueOf(m.reqStr("role"))) {
                Role.PARENT -> Parent(m.reqStr("userId"), m.reqStr("displayName"), m.reqStr("email"))
                Role.STUDENT -> Student(m.reqStr("userId"), m.reqStr("displayName"), m.reqStr("email"))
            }
        }.getOrNull()
    }

    fun saveSession(result: AuthResult) {
        authToken = result.token
        currentUser = result.user
        secure.putString(
            "currentUser",
            MiniJson.stringify(
                linkedMapOf(
                    "userId" to result.user.userId,
                    "displayName" to result.user.displayName,
                    "email" to result.user.email,
                    "role" to result.user.role.name
                )
            )
        )
    }

    fun logout() {
        authToken = null
        currentUser = null
        activeLink = null
        secure.putString("currentUser", null)
    }

    fun persistPolicyAgent() {
        prefs.edit().putString("policyAgentState", policyAgent.toJson()).apply()
    }

    fun hasUsageAccess(): Boolean = context.getSystemService(AppOpsManager::class.java)
        .unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED

    fun isUnlocked(): Boolean = context.getSystemService(PowerManager::class.java).isInteractive &&
        !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    fun permissionState(): PermissionState {
        val mic = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasLight = context.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_LIGHT) != null
        return PermissionState(
            usageAccess = hasUsageAccess(),
            enforcementAccess = MonitorService.isAlive() && !MonitorService.interrupted,
            microphone = mic,
            lightSensorAvailable = hasLight,
            soundWarningEnabled = soundWarningEnabled,
            brightnessWarningEnabled = brightnessWarningEnabled
        )
    }

    fun updateWarningSettings(scrollMinutes: Int, soundEnabled: Boolean, brightnessEnabled: Boolean) {
        monitor.scrollThresholdMinutes = scrollMinutes.coerceIn(1, 180)
        soundWarningEnabled = soundEnabled
        brightnessWarningEnabled = brightnessEnabled
        prefs.edit().putInt("scrollThresholdMin", monitor.scrollThresholdMinutes).apply()
    }

    fun dynamicProtectedPackages(): Set<String> {
        val set = mutableSetOf(context.packageName)
        runCatching {
            context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage?.let { set.add(it) }
        }
        runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            @Suppress("DEPRECATION")
            val resolved = context.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            resolved?.activityInfo?.packageName?.let { set.add(it) }
        }
        return set
    }

    fun installedEligibleApps(): List<InstalledAppInfo> {
        val pm = context.packageManager
        val protectedSet = dynamicProtectedPackages()
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val resolved = pm.queryIntentActivities(launcherIntent, 0)
        val byPkg = linkedMapOf<String, String>()
        resolved.forEach { ri ->
            val pkg = ri.activityInfo?.packageName ?: return@forEach
            if (ProtectedApps.isEligible(pkg, protectedSet) && pkg !in byPkg) {
                val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
                byPkg[pkg] = label.ifBlank { pkg }
            }
        }
        return byPkg.entries.map { InstalledAppInfo(it.key, it.value) }.sortedBy { it.appName.lowercase() }
    }

    fun appDisplayName(pkg: String): String {
        return appNameCache.getOrPut(pkg) {
            runCatching {
                @Suppress("DEPRECATION")
                val info = context.packageManager.getApplicationInfo(pkg, 0)
                context.packageManager.getApplicationLabel(info).toString().ifBlank { pkg }
            }.getOrDefault(pkg)
        }
    }

    @Synchronized
    fun observe(pkg: String?, start: Long, end: Long, counting: Boolean) {
        if (end <= start) return
        val span = Span(start, end)
        coveredSpans = Intervals.merge(coveredSpans + span)
        if (counting && pkg != null) {
            allActivitySpans = Intervals.merge(allActivitySpans + span)
            if (ProtectedApps.isEligible(pkg, dynamicProtectedPackages())) {
                livePerApp[pkg] = Intervals.merge((livePerApp[pkg] ?: emptyList()) + span)
            }
        }
        if (end - lastUsagePersistAt >= 15_000L) {
            persistUsage(end)
        }
    }

    @Synchronized
    fun flushUsage(now: Long = System.currentTimeMillis()) {
        persistUsage(now)
    }

    private fun persistUsage(now: Long) {
        lastUsagePersistAt = now
        val oldest = dayStart(now, ZoneId.systemDefault()) - 7 * 86_400_000L
        coveredSpans = Intervals.clip(coveredSpans, oldest, now)
        allActivitySpans = Intervals.clip(allActivitySpans, oldest, now)
        livePerApp = livePerApp.mapValues { (_, list) -> Intervals.clip(list, oldest, now) }
            .filterValues { it.isNotEmpty() }.toMutableMap()
        historyPerApp = historyPerApp.mapValues { (_, list) -> Intervals.clip(list, oldest, now) }
            .filterValues { it.isNotEmpty() }.toMutableMap()
        prefs.edit()
            .putString("livePerApp", encodePerApp(livePerApp))
            .putString("historyPerApp", encodePerApp(historyPerApp))
            .putString("coveredSpans", encodeSpans(coveredSpans))
            .putString("allActivitySpans", encodeSpans(allActivitySpans))
            .apply()
    }

    fun refreshHistory(now: Long = System.currentTimeMillis(), completed: (() -> Unit)? = null) {
        if (!hasUsageAccess()) {
            queryFailed = true
            historyNote = "Usage access is off. Enable Usage Access to track daily app time."
            completed?.invoke()
            return
        }
        if (loadingHistory) {
            completed?.invoke()
            return
        }
        loadingHistory = true
        worker.execute {
            try {
                val zone = ZoneId.systemDefault()
                val windowStart = dayStart(now, zone) - 6 * 86_400_000L
                val raw = context.getSystemService(UsageStatsManager::class.java)
                    .queryEvents(windowStart - 86_400_000L, now)
                    ?: throw IllegalStateException("Usage history unavailable")
                val events = mutableListOf<AppEvent>()
                val event = UsageEvents.Event()
                while (raw.hasNextEvent()) {
                    raw.getNextEvent(event)
                    val kind = when (event.eventType) {
                        UsageEvents.Event.ACTIVITY_RESUMED -> EventKind.RESUME
                        UsageEvents.Event.ACTIVITY_PAUSED -> EventKind.PAUSE
                        UsageEvents.Event.SCREEN_NON_INTERACTIVE -> EventKind.SCREEN_OFF
                        UsageEvents.Event.SCREEN_INTERACTIVE -> EventKind.SCREEN_ON
                        UsageEvents.Event.KEYGUARD_SHOWN -> EventKind.LOCK
                        UsageEvents.Event.KEYGUARD_HIDDEN -> EventKind.UNLOCK
                        UsageEvents.Event.DEVICE_SHUTDOWN -> EventKind.SHUTDOWN
                        UsageEvents.Event.DEVICE_STARTUP -> EventKind.STARTUP
                        else -> null
                    }
                    if (kind != null) events.add(AppEvent(event.timeStamp, kind, event.packageName ?: ""))
                }
                val excluded = dynamicProtectedPackages()
                val replay = AppUsageReplay.replayPerApp(events, windowStart, now, excluded)
                main.post {
                    if (hasUsageAccess()) {
                        foregroundFromHistory = replay.foreground
                        queryFailed = false
                        historyNote = if (!replay.hasEvents) "Android returned no recent usage events yet; live tracking continues." else null
                        if (replay.hasEvents) {
                            replay.perAppSpans.forEach { (pkg, spans) ->
                                historyPerApp[pkg] = Intervals.merge((historyPerApp[pkg] ?: emptyList()) + spans)
                            }
                            allActivitySpans = Intervals.merge(allActivitySpans + replay.allActiveSpans)
                        }
                        persistUsage(System.currentTimeMillis())
                    } else {
                        queryFailed = true
                        historyNote = "Usage access is off."
                    }
                    loadingHistory = false
                    completed?.invoke()
                }
            } catch (_: RuntimeException) {
                main.post {
                    queryFailed = true
                    historyNote = "Android usage history is unavailable."
                    loadingHistory = false
                    completed?.invoke()
                }
            }
        }
    }

    @Synchronized
    fun mergedPerAppSpans(now: Long = System.currentTimeMillis()): Map<String, List<Span>> {
        val result = linkedMapOf<String, List<Span>>()
        val allKeys = livePerApp.keys + historyPerApp.keys
        allKeys.forEach { pkg ->
            val live = livePerApp[pkg] ?: emptyList()
            val hist = Intervals.subtract(historyPerApp[pkg] ?: emptyList(), coveredSpans)
            val merged = Intervals.merge(live + hist)
            if (merged.isNotEmpty()) result[pkg] = merged
        }
        return result
    }

    fun localDailyReport(date: LocalDate = LocalDate.now(), now: Long = System.currentTimeMillis()): DailyUsageReport {
        val zone = ZoneId.systemDefault()
        val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = minOf(date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(), now)
        val perAppMs = linkedMapOf<String, Long>()
        mergedPerAppSpans(now).forEach { (pkg, spans) ->
            val dur = Intervals.duration(Intervals.clip(spans, start, end))
            if (dur > 0L) perAppMs[pkg] = dur
        }
        return DailyUsageReport(date, perAppMs, perAppMs.values.sum(), lastSyncTime)
    }

    fun localWeeklyReport(endDate: LocalDate = LocalDate.now(), now: Long = System.currentTimeMillis()): WeeklyReport {
        val zone = ZoneId.systemDefault()
        val allSpans = mergedPerAppSpans(now)
        val dailyTotals = linkedMapOf<LocalDate, Long>()
        for (offset in 6 downTo 0) {
            val d = endDate.minusDays(offset.toLong())
            val start = d.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            dailyTotals[d] = allSpans.values.sumOf { Intervals.duration(Intervals.clip(it, start, end)) }
        }
        val sleep = SleepEstimator.estimate(allActivitySpans, endDate, zone)
        return WeeklyReport(endDate, dailyTotals, dailyTotals.values.sum(), sleep, lastSyncTime)
    }

    fun startFocusSession(selectedApps: Set<String>, durationMinutes: Int) {
        val now = System.currentTimeMillis()
        val clean = selectedApps.filter { ProtectedApps.isEligible(it, dynamicProtectedPackages()) }.toSet()
        require(clean.isNotEmpty()) { "Select at least one eligible app." }
        val session = FocusSession(
            sessionId = "fs_${UUID.randomUUID().toString().take(8)}",
            selectedApps = clean,
            startTime = now,
            endTime = now + durationMinutes.coerceIn(1, 240) * 60_000L
        )
        policyAgent.setFocusSession(session, now)
        persistPolicyAgent()
    }

    fun stopFocusSession() {
        policyAgent.setFocusSession(null, System.currentTimeMillis())
        persistPolicyAgent()
    }

    /** Student device sync: upload usage intervals, poll rules/revocations, apply via PolicyAgent, send acks (FR-09, FR-10). */
    fun syncStudentDeviceAsync(onDone: (() -> Unit)? = null) {
        val user = currentUser
        val token = authToken
        if (user == null || token == null || user.role != Role.STUDENT || syncingRemote) {
            onDone?.invoke()
            return
        }
        syncingRemote = true
        worker.execute {
            try {
                val c = client()
                val now = System.currentTimeMillis()
                val spansSnapshot = mergedPerAppSpans(now)
                val allSnapshot = allActivitySpans.toList()
                val appsSnapshot = installedEligibleApps()
                val uploadedAt = c.uploadUsage(token, deviceId, spansSnapshot, allSnapshot, appsSnapshot)
                val payload = c.pollDeviceSync(token, deviceId)

                payload.revokedLinkIds.forEach { revokedId ->
                    policyAgent.clearLinkRules(revokedId, now)
                }
                if (payload.activeLink != null) {
                    policyAgent.setLinkMetadata(payload.activeLink.linkId, payload.activeLink.parentName)
                } else if (policyAgent.activeLinkId != null) {
                    policyAgent.clearLinkRules(policyAgent.activeLinkId!!, now)
                }

                val extraProtected = dynamicProtectedPackages()
                val alreadyApplied = policyAgent.currentParentRules().associateBy { it.appId }
                payload.rules.forEach { rule ->
                    val local = alreadyApplied[rule.appId]
                    val receipt = policyAgent.apply(rule, System.currentTimeMillis(), extraProtected)
                    val alreadySyncedSame = rule.ackStatus == AckStatus.APPLIED &&
                        local != null && local.linkId == rule.linkId &&
                        local.revision == rule.revision && receipt.status == AckStatus.APPLIED
                    if (!alreadySyncedSame) {
                        c.acknowledgeRule(token, receipt)
                    }
                }

                activeLink = payload.activeLink
                lastSyncTime = maxOf(uploadedAt, payload.serverTime)
                prefs.edit().putLong("lastSyncTime", lastSyncTime).apply()
                persistPolicyAgent()
                syncError = null
            } catch (e: Exception) {
                syncError = e.message ?: "Sync paused (offline)"
            } finally {
                syncingRemote = false
                if (onDone != null) main.post { onDone() }
            }
        }
    }

    fun runAsync(block: () -> Unit) {
        worker.execute { block() }
    }

    private fun encodeSpans(spans: List<Span>): String =
        MiniJson.stringify(spans.map { listOf(it.start, it.end) })

    private fun decodeSpans(raw: String?): List<Span> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            MiniJson.parse(raw).asArr().map { pair ->
                val arr = pair.asArr()
                Span((arr[0] as Number).toLong(), (arr[1] as Number).toLong())
            }
        }.getOrDefault(emptyList())
    }

    private fun encodePerApp(map: Map<String, List<Span>>): String =
        MiniJson.stringify(map.mapValues { (_, list) -> list.map { listOf(it.start, it.end) } })

    private fun decodePerApp(raw: String?): MutableMap<String, List<Span>> {
        if (raw.isNullOrBlank()) return linkedMapOf()
        return runCatching {
            val out = linkedMapOf<String, List<Span>>()
            MiniJson.parseObject(raw).forEach { (k, v) ->
                out[k] = v.asArr().map { pair ->
                    val arr = pair.asArr()
                    Span((arr[0] as Number).toLong(), (arr[1] as Number).toLong())
                }
            }
            out
        }.getOrDefault(linkedMapOf())
    }
}
