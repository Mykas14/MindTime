package org.mindtime.app

import android.content.Context
import org.mindtime.app.core.*
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.ZoneId

interface MindTimeClient {
    fun register(name: String, email: String, password: String, role: Role): AuthResult
    fun login(email: String, password: String): AuthResult
    fun createPairingCode(token: String): PairingCode
    fun previewPairingCode(token: String, code: String): PairingCode
    fun confirmPairing(token: String, code: String, deviceId: String, deviceName: String): FamilyLink
    fun getLinks(token: String, deviceId: String? = null): List<FamilyLink>
    fun unlinkDevice(token: String, linkId: String): FamilyLink
    fun uploadUsage(
        token: String,
        deviceId: String,
        perAppSpans: Map<String, List<Span>>,
        allActivitySpans: List<Span>,
        installedApps: List<InstalledAppInfo>
    ): Long
    fun getEligibleApps(token: String, deviceId: String): List<InstalledAppInfo>
    fun getDailyReport(token: String, deviceId: String, date: LocalDate, zone: ZoneId): DailyUsageReport
    fun getWeeklyReport(token: String, deviceId: String, endDate: LocalDate, zone: ZoneId): WeeklyReport
    fun setRule(token: String, linkId: String, appId: String, appName: String, state: RuleState): AppRule
    fun getRules(token: String, linkId: String): List<AppRule>
    fun pollDeviceSync(token: String, deviceId: String): DeviceSyncPayload
    fun acknowledgeRule(token: String, receipt: AckReceipt): Boolean
}

/** In-process persisted PolicyService so one Android phone can demonstrate Parent & Student roles offline. */
class LocalDemoClient(context: Context) : MindTimeClient {
    private val prefs = context.getSharedPreferences("mindtime_demo_server", Context.MODE_PRIVATE)
    private val service = PolicyService()

    init {
        prefs.getString("state", null)?.let { runCatching { service.restoreState(it) } }
    }

    private fun save() {
        prefs.edit().putString("state", service.serializeState()).commit()
    }

    override fun register(name: String, email: String, password: String, role: Role): AuthResult =
        service.register(name, email, password, role).also { save() }

    override fun login(email: String, password: String): AuthResult =
        service.login(email, password).also { save() }

    override fun createPairingCode(token: String): PairingCode {
        val user = service.authenticateToken(token)
        return service.createPairingCode(user.userId).also { save() }
    }

    override fun previewPairingCode(token: String, code: String): PairingCode {
        service.authenticateToken(token)
        return service.previewPairingCode(code)
    }

    override fun confirmPairing(token: String, code: String, deviceId: String, deviceName: String): FamilyLink {
        val user = service.authenticateToken(token)
        return service.confirmPairing(code, user.userId, deviceId, deviceName).also { save() }
    }

    override fun getLinks(token: String, deviceId: String?): List<FamilyLink> {
        val user = service.authenticateToken(token)
        return when (user.role) {
            Role.PARENT -> service.getLinksForParent(user.userId)
            Role.STUDENT -> listOfNotNull(service.getActiveLinkForStudent(user.userId, deviceId))
        }
    }

    override fun unlinkDevice(token: String, linkId: String): FamilyLink {
        val user = service.authenticateToken(token)
        return service.unlinkDevice(user.userId, linkId).also { save() }
    }

    override fun uploadUsage(
        token: String,
        deviceId: String,
        perAppSpans: Map<String, List<Span>>,
        allActivitySpans: List<Span>,
        installedApps: List<InstalledAppInfo>
    ): Long {
        val user = service.authenticateToken(token)
        return service.uploadUsage(user.userId, deviceId, perAppSpans, allActivitySpans, installedApps).also { save() }
    }

    override fun getEligibleApps(token: String, deviceId: String): List<InstalledAppInfo> {
        val user = service.authenticateToken(token)
        return service.getEligibleApps(user.userId, deviceId)
    }

    override fun getDailyReport(token: String, deviceId: String, date: LocalDate, zone: ZoneId): DailyUsageReport {
        val user = service.authenticateToken(token)
        return service.getDailyReport(user.userId, deviceId, date, zone)
    }

    override fun getWeeklyReport(token: String, deviceId: String, endDate: LocalDate, zone: ZoneId): WeeklyReport {
        val user = service.authenticateToken(token)
        return service.getWeeklyReport(user.userId, deviceId, endDate, zone)
    }

    override fun setRule(token: String, linkId: String, appId: String, appName: String, state: RuleState): AppRule {
        val user = service.authenticateToken(token)
        return service.setRule(user.userId, linkId, appId, appName, state).also { save() }
    }

    override fun getRules(token: String, linkId: String): List<AppRule> {
        val user = service.authenticateToken(token)
        return service.getRulesForParent(user.userId, linkId)
    }

    override fun pollDeviceSync(token: String, deviceId: String): DeviceSyncPayload {
        val user = service.authenticateToken(token)
        return service.pollDeviceSync(user.userId, deviceId).also { save() }
    }

    override fun acknowledgeRule(token: String, receipt: AckReceipt): Boolean {
        val user = service.authenticateToken(token)
        return service.acknowledgeRule(user.userId, receipt).also { save() }
    }
}

/** HTTP/HTTPS client connecting to MindTimeServer. */
class HttpMindTimeClient(baseUrl: String) : MindTimeClient {
    private val base = baseUrl.trim().trimEnd('/')

    private fun request(
        method: String,
        path: String,
        token: String? = null,
        body: Map<String, Any?>? = null
    ): Map<String, Any?> {
        val conn = (URL("$base$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 4_000
            readTimeout = 5_000
            setRequestProperty("Accept", "application/json")
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                outputStream.use { it.write(MiniJson.stringify(body).toByteArray(StandardCharsets.UTF_8)) }
            }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
        val raw = stream?.readBytes()?.toString(StandardCharsets.UTF_8) ?: "{}"
        val json = runCatching { MiniJson.parseObject(raw) }.getOrDefault(emptyMap())
        if (code !in 200..299) {
            val err = json.str("error") ?: "HTTP $code"
            when (code) {
                401, 403 -> throw SecurityException(err)
                400 -> throw IllegalArgumentException(err)
                409 -> throw IllegalStateException(err)
                else -> throw IOException(err)
            }
        }
        return json
    }

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")

    override fun register(name: String, email: String, password: String, role: Role): AuthResult {
        val res = request("POST", "/api/auth/register", body = linkedMapOf(
            "displayName" to name, "email" to email, "password" to password, "role" to role.name
        ))
        return parseAuth(res)
    }

    override fun login(email: String, password: String): AuthResult {
        val res = request("POST", "/api/auth/login", body = linkedMapOf("email" to email, "password" to password))
        return parseAuth(res)
    }

    private fun parseAuth(m: Map<String, Any?>): AuthResult {
        val u = m["user"].asObj()
        val role = Role.valueOf(u.reqStr("role"))
        val user = when (role) {
            Role.PARENT -> Parent(u.reqStr("userId"), u.reqStr("displayName"), u.reqStr("email"))
            Role.STUDENT -> Student(u.reqStr("userId"), u.reqStr("displayName"), u.reqStr("email"))
        }
        return AuthResult(m.reqStr("token"), user)
    }

    override fun createPairingCode(token: String): PairingCode =
        parsePairing(request("POST", "/api/pairing/create", token = token, body = emptyMap()))

    override fun previewPairingCode(token: String, code: String): PairingCode =
        parsePairing(request("GET", "/api/pairing/preview?code=${enc(code)}", token = token))

    override fun confirmPairing(token: String, code: String, deviceId: String, deviceName: String): FamilyLink =
        parseLink(request("POST", "/api/pairing/confirm", token = token, body = linkedMapOf(
            "code" to code, "deviceId" to deviceId, "deviceName" to deviceName
        )))

    override fun getLinks(token: String, deviceId: String?): List<FamilyLink> {
        val suffix = if (deviceId != null) "?deviceId=${enc(deviceId)}" else ""
        return request("GET", "/api/links$suffix", token = token)["links"].asArr().map { parseLink(it.asObj()) }
    }

    override fun unlinkDevice(token: String, linkId: String): FamilyLink =
        parseLink(request("POST", "/api/links/unlink", token = token, body = linkedMapOf("linkId" to linkId)))

    override fun uploadUsage(
        token: String,
        deviceId: String,
        perAppSpans: Map<String, List<Span>>,
        allActivitySpans: List<Span>,
        installedApps: List<InstalledAppInfo>
    ): Long {
        val res = request("POST", "/api/usage/upload", token = token, body = linkedMapOf(
            "deviceId" to deviceId,
            "perAppSpans" to perAppSpans.mapValues { (_, list) -> list.map { listOf(it.start, it.end) } },
            "allActivitySpans" to allActivitySpans.map { listOf(it.start, it.end) },
            "installedApps" to installedApps.map { linkedMapOf("appId" to it.appId, "appName" to it.appName) }
        ))
        return res.num("lastSyncTime") ?: System.currentTimeMillis()
    }

    override fun getEligibleApps(token: String, deviceId: String): List<InstalledAppInfo> =
        request("GET", "/api/apps?deviceId=${enc(deviceId)}", token = token)["apps"].asArr().map {
            val m = it.asObj()
            InstalledAppInfo(m.reqStr("appId"), m.str("appName") ?: m.reqStr("appId"))
        }

    override fun getDailyReport(token: String, deviceId: String, date: LocalDate, zone: ZoneId): DailyUsageReport {
        val res = request("GET", "/api/reports/daily?deviceId=${enc(deviceId)}&date=${enc(date.toString())}&zone=${enc(zone.id)}", token = token)
        val perApp = res["perAppMs"].asObj().mapValues { (_, v) -> (v as? Number)?.toLong() ?: 0L }
        return DailyUsageReport(LocalDate.parse(res.reqStr("date")), perApp, res.num("totalMs") ?: 0L, res.num("lastSyncTime") ?: 0L)
    }

    override fun getWeeklyReport(token: String, deviceId: String, endDate: LocalDate, zone: ZoneId): WeeklyReport {
        val res = request("GET", "/api/reports/weekly?deviceId=${enc(deviceId)}&date=${enc(endDate.toString())}&zone=${enc(zone.id)}", token = token)
        val daily = linkedMapOf<LocalDate, Long>()
        res["dailyTotalsMs"].asObj().forEach { (k, v) -> daily[LocalDate.parse(k)] = (v as? Number)?.toLong() ?: 0L }
        val sm = res["sleepEstimate"].asObj()
        val sleep = SleepEstimate(
            date = LocalDate.parse(sm.reqStr("date")),
            startTime = sm.num("startTime"),
            endTime = sm.num("endTime"),
            durationMs = sm.num("durationMs"),
            available = sm.bool("available") ?: false,
            label = sm.str("label") ?: "Unavailable"
        )
        return WeeklyReport(LocalDate.parse(res.reqStr("endDate")), daily, res.num("totalMs") ?: 0L, sleep, res.num("lastSyncTime") ?: 0L)
    }

    override fun setRule(token: String, linkId: String, appId: String, appName: String, state: RuleState): AppRule =
        AppRule.fromMap(request("POST", "/api/rules", token = token, body = linkedMapOf(
            "linkId" to linkId, "appId" to appId, "appName" to appName, "state" to state.name
        )))

    override fun getRules(token: String, linkId: String): List<AppRule> =
        request("GET", "/api/rules?linkId=${enc(linkId)}", token = token)["rules"].asArr().map { AppRule.fromMap(it.asObj()) }

    override fun pollDeviceSync(token: String, deviceId: String): DeviceSyncPayload {
        val res = request("GET", "/api/device/sync?deviceId=${enc(deviceId)}", token = token)
        val link = res["activeLink"]?.let { val m = it.asObj(); if (m.isEmpty()) null else parseLink(m) }
        val revoked = res["revokedLinkIds"].asArr().mapNotNull { it as? String }
        val rules = res["rules"].asArr().map { AppRule.fromMap(it.asObj()) }
        return DeviceSyncPayload(link, revoked, rules, res.num("serverTime") ?: System.currentTimeMillis())
    }

    override fun acknowledgeRule(token: String, receipt: AckReceipt): Boolean =
        request("POST", "/api/rules/ack", token = token, body = receipt.toMap()).bool("accepted") ?: false

    private fun parsePairing(m: Map<String, Any?>) = PairingCode(
        m.reqStr("code"), m.reqStr("parentId"), m.reqStr("parentName"),
        m.num("createdAt") ?: 0L, m.num("expiresAt") ?: 0L, m.bool("used") ?: false
    )

    private fun parseLink(m: Map<String, Any?>) = FamilyLink(
        m.reqStr("linkId"), m.reqStr("parentId"), m.reqStr("parentName"),
        m.reqStr("deviceId"), m.reqStr("deviceName"), m.reqStr("studentId"),
        m.bool("active") ?: true, m.num("linkedAt") ?: 0L, m.num("revokedAt")
    )
}
