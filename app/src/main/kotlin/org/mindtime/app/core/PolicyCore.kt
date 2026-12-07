package org.mindtime.app.core

import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Essential calling, emergency, and device-management apps excluded from blocking (FR-07, AC-05). */
object ProtectedApps {
    val STATIC_PROTECTED = setOf(
        "org.mindtime.app",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.android.server.telecom",
        "com.android.phone",
        "com.android.emergency",
        "com.google.android.emergency",
        "com.android.settings",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.launcher",
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher",
        "com.sec.android.app.launcher"
    )

    private val PROTECTED_KEYWORDS = listOf("dialer", "telecom", "emergency", "incallui")

    fun isProtected(appId: String, extraProtected: Set<String> = emptySet()): Boolean {
        val lower = appId.lowercase()
        if (lower in STATIC_PROTECTED || lower in extraProtected.map { it.lowercase() }) return true
        return PROTECTED_KEYWORDS.any { lower.contains(it) }
    }

    fun isEligible(appId: String, extraProtected: Set<String> = emptySet()): Boolean =
        appId.isNotBlank() && !isProtected(appId, extraProtected)
}

enum class RuleState { BLOCK, ALLOW }
enum class AckStatus { PENDING, APPLIED, ACTION_REQUIRED }

/** Encapsulates one app rule's revision, desired state, and confirmation status (FR-07, FR-09). */
class AppRule(
    val linkId: String,
    val deviceId: String,
    val appId: String,
    val appName: String,
    desiredState: RuleState,
    revision: Long,
    val updatedAt: Long,
    ackStatus: AckStatus = AckStatus.PENDING,
    ackReason: String? = null,
    lastConfirmedAt: Long? = null
) {
    var desiredState: RuleState = desiredState
        private set
    var revision: Long = revision
        private set
    var ackStatus: AckStatus = ackStatus
        private set
    var ackReason: String? = ackReason
        private set
    var lastConfirmedAt: Long? = lastConfirmedAt
        private set

    /** Records an acknowledgement only when the receipt matches the rule's exact revision (AC-04). */
    fun acknowledge(receiptRevision: Long, status: AckStatus, reason: String?, timestamp: Long): Boolean {
        if (receiptRevision != revision) return false
        ackStatus = status
        ackReason = reason
        lastConfirmedAt = timestamp
        return true
    }

    fun toMap(): Map<String, Any?> = linkedMapOf(
        "linkId" to linkId,
        "deviceId" to deviceId,
        "appId" to appId,
        "appName" to appName,
        "desiredState" to desiredState.name,
        "revision" to revision,
        "updatedAt" to updatedAt,
        "ackStatus" to ackStatus.name,
        "ackReason" to ackReason,
        "lastConfirmedAt" to lastConfirmedAt
    )

    companion object {
        fun fromMap(m: Map<String, Any?>): AppRule = AppRule(
            linkId = m.reqStr("linkId"),
            deviceId = m.reqStr("deviceId"),
            appId = m.reqStr("appId"),
            appName = m.str("appName") ?: m.reqStr("appId"),
            desiredState = RuleState.valueOf(m.reqStr("desiredState")),
            revision = m.num("revision") ?: 1L,
            updatedAt = m.num("updatedAt") ?: 0L,
            ackStatus = m.str("ackStatus")?.let { AckStatus.valueOf(it) } ?: AckStatus.PENDING,
            ackReason = m.str("ackReason"),
            lastConfirmedAt = m.num("lastConfirmedAt")
        )
    }
}

/** Student-created timed focus session (FR-04). */
data class FocusSession(
    val sessionId: String,
    val selectedApps: Set<String>,
    val startTime: Long,
    val endTime: Long
) {
    fun isActive(now: Long): Boolean = now in startTime until endTime
    fun blocks(appId: String, now: Long): Boolean = isActive(now) && appId in selectedApps
    fun remainingMs(now: Long): Long = (endTime - now).coerceAtLeast(0L)

    fun toMap(): Map<String, Any?> = linkedMapOf(
        "sessionId" to sessionId,
        "selectedApps" to selectedApps.toList(),
        "startTime" to startTime,
        "endTime" to endTime
    )

    companion object {
        fun fromMap(m: Map<String, Any?>): FocusSession = FocusSession(
            sessionId = m.reqStr("sessionId"),
            selectedApps = m["selectedApps"].asArr().mapNotNull { it as? String }.toSet(),
            startTime = m.num("startTime") ?: 0L,
            endTime = m.num("endTime") ?: 0L
        )
    }
}

data class AckReceipt(
    val linkId: String,
    val deviceId: String,
    val appId: String,
    val revision: Long,
    val status: AckStatus,
    val reason: String?,
    val timestamp: Long
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "linkId" to linkId,
        "deviceId" to deviceId,
        "appId" to appId,
        "revision" to revision,
        "status" to status.name,
        "reason" to reason,
        "timestamp" to timestamp
    )

    companion object {
        fun fromMap(m: Map<String, Any?>): AckReceipt = AckReceipt(
            linkId = m.reqStr("linkId"),
            deviceId = m.reqStr("deviceId"),
            appId = m.reqStr("appId"),
            revision = m.num("revision") ?: 0L,
            status = AckStatus.valueOf(m.reqStr("status")),
            reason = m.str("reason"),
            timestamp = m.num("timestamp") ?: 0L
        )
    }
}

/** Abstraction over OS-specific app restriction enforcement (NFR-05). */
interface PolicyEnforcer {
    fun hasEnforcementCapability(): Boolean
    fun capabilityFailureReason(): String?
    fun onEffectiveBlocksChanged(blockedApps: Map<String, String>)
}

/** Combines parent AppRules and student FocusSessions on the child device (FR-04, FR-08, AC-04..AC-07). */
class PolicyAgent(private val enforcer: PolicyEnforcer) {
    var appliedRevision: Long = 0L
        private set
    private val appliedRules = linkedMapOf<String, AppRule>() // key: appId
    var activeFocusSession: FocusSession? = null
        private set
    var activeLinkId: String? = null
        private set
    var activeParentName: String? = null
        private set

    fun setLinkMetadata(linkId: String?, parentName: String?) {
        activeLinkId = linkId
        activeParentName = parentName
    }

    @Synchronized
    fun apply(rule: AppRule, now: Long = System.currentTimeMillis(), extraProtected: Set<String> = emptySet()): AckReceipt {
        if (ProtectedApps.isProtected(rule.appId, extraProtected)) {
            return AckReceipt(rule.linkId, rule.deviceId, rule.appId, rule.revision,
                AckStatus.ACTION_REQUIRED, "Protected system or calling app cannot be restricted.", now)
        }
        val existing = appliedRules[rule.appId]
        if (existing != null && existing.linkId == rule.linkId && rule.revision < existing.revision) {
            return AckReceipt(rule.linkId, rule.deviceId, rule.appId, existing.revision,
                existing.ackStatus, existing.ackReason, existing.lastConfirmedAt ?: now)
        }
        if (!enforcer.hasEnforcementCapability()) {
            val reason = enforcer.capabilityFailureReason() ?: "App protection permission missing. Enable Accessibility in settings."
            return AckReceipt(rule.linkId, rule.deviceId, rule.appId, rule.revision, AckStatus.ACTION_REQUIRED, reason, now)
        }
        val stored = AppRule(
            linkId = rule.linkId,
            deviceId = rule.deviceId,
            appId = rule.appId,
            appName = rule.appName,
            desiredState = rule.desiredState,
            revision = rule.revision,
            updatedAt = rule.updatedAt,
            ackStatus = AckStatus.APPLIED,
            ackReason = null,
            lastConfirmedAt = now
        )
        appliedRules[rule.appId] = stored
        if (rule.revision > appliedRevision) appliedRevision = rule.revision
        notifyEnforcer(now)
        return AckReceipt(rule.linkId, rule.deviceId, rule.appId, rule.revision, AckStatus.APPLIED, null, now)
    }

    @Synchronized
    fun setFocusSession(session: FocusSession?, now: Long = System.currentTimeMillis()) {
        activeFocusSession = session?.takeIf { it.isActive(now) }
        notifyEnforcer(now)
    }

    @Synchronized
    fun clearLinkRules(linkId: String, now: Long = System.currentTimeMillis()) {
        val iter = appliedRules.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value.linkId == linkId) iter.remove()
        }
        if (activeLinkId == linkId) {
            activeLinkId = null
            activeParentName = null
        }
        notifyEnforcer(now)
    }

    @Synchronized
    fun currentParentRules(): List<AppRule> = appliedRules.values.toList()

    /** Returns the human-readable restriction reason if the app is currently blocked, or null if allowed. */
    @Synchronized
    fun effectiveBlockReason(appId: String, now: Long = System.currentTimeMillis(), extraProtected: Set<String> = emptySet()): String? {
        if (ProtectedApps.isProtected(appId, extraProtected)) return null
        val parentRule = appliedRules[appId]
        if (parentRule != null && parentRule.desiredState == RuleState.BLOCK) {
            val by = activeParentName?.let { " by Parent ($it)" } ?: " by Parent"
            return "Blocked$by · Rule rev ${parentRule.revision}"
        }
        val focus = activeFocusSession
        if (focus != null && focus.blocks(appId, now)) {
            val mins = ((focus.remainingMs(now) + 59_999L) / 60_000L).coerceAtLeast(1L)
            return "Paused by Focus Session · ${mins}m remaining"
        }
        return null
    }

    private fun notifyEnforcer(now: Long) {
        val blocked = linkedMapOf<String, String>()
        appliedRules.values.filter { it.desiredState == RuleState.BLOCK }.forEach {
            effectiveBlockReason(it.appId, now)?.let { reason -> blocked[it.appId] = reason }
        }
        activeFocusSession?.takeIf { it.isActive(now) }?.selectedApps?.forEach { appId ->
            if (appId !in blocked) effectiveBlockReason(appId, now)?.let { reason -> blocked[appId] = reason }
        }
        enforcer.onEffectiveBlocksChanged(blocked)
    }

    @Synchronized
    fun toJson(): String = MiniJson.stringify(
        linkedMapOf(
            "appliedRevision" to appliedRevision,
            "activeLinkId" to activeLinkId,
            "activeParentName" to activeParentName,
            "rules" to appliedRules.values.map { it.toMap() },
            "focusSession" to activeFocusSession?.toMap()
        )
    )

    @Synchronized
    fun restoreFromJson(json: String, now: Long = System.currentTimeMillis()) {
        if (json.isBlank()) return
        val obj = runCatching { MiniJson.parseObject(json) }.getOrNull() ?: return
        appliedRevision = obj.num("appliedRevision") ?: 0L
        activeLinkId = obj.str("activeLinkId")
        activeParentName = obj.str("activeParentName")
        appliedRules.clear()
        obj["rules"].asArr().forEach { item ->
            val rule = AppRule.fromMap(item.asObj())
            appliedRules[rule.appId] = rule
        }
        activeFocusSession = obj["focusSession"]?.let {
            val m = it.asObj()
            if (m.isEmpty()) null else FocusSession.fromMap(m).takeIf { fs -> fs.isActive(now) }
        }
    }
}

data class InstalledAppInfo(val appId: String, val appName: String)

data class DeviceSyncPayload(
    val activeLink: FamilyLink?,
    val revokedLinkIds: List<String>,
    val rules: List<AppRule>,
    val serverTime: Long
)

data class AuthResult(val token: String, val user: User)

/** Authorizes parent changes, coordinates pairing/unlinking, stores latest rules, and reconciles acks (FR-01..FR-10). */
class PolicyService(private val clock: () -> Long = { System.currentTimeMillis() }) {
    private class AccountRecord(
        val userId: String,
        val displayName: String,
        val email: String,
        val role: Role,
        val saltBase64: String,
        val passwordHashBase64: String
    ) {
        fun toUser(): User = when (role) {
            Role.PARENT -> Parent(userId, displayName, email)
            Role.STUDENT -> Student(userId, displayName, email)
        }
    }

    private val random = SecureRandom()
    private val accountsByEmail = linkedMapOf<String, AccountRecord>()
    private val accountsById = linkedMapOf<String, AccountRecord>()
    private val tokens = linkedMapOf<String, String>() // token -> userId
    private val pairingCodes = linkedMapOf<String, PairingCode>()
    private val links = linkedMapOf<String, FamilyLink>()
    private val pendingRevocations = linkedMapOf<String, MutableList<String>>() // deviceId -> revoked linkIds
    private val rulesByKey = linkedMapOf<String, AppRule>() // "$linkId::$appId" -> AppRule
    private val perDeviceAppSpans = linkedMapOf<String, MutableMap<String, List<Span>>>()
    private val perDeviceAllSpans = linkedMapOf<String, List<Span>>()
    private val perDeviceApps = linkedMapOf<String, List<InstalledAppInfo>>()
    private val perDeviceLastSync = linkedMapOf<String, Long>()
    private val deviceOwners = linkedMapOf<String, String>() // deviceId -> studentId
    private var latestRevision = 0L

    @Synchronized
    fun register(displayName: String, email: String, password: String, role: Role): AuthResult {
        val cleanEmail = email.trim().lowercase()
        require(displayName.isNotBlank()) { "Display name is required." }
        require(cleanEmail.contains("@")) { "Enter a valid email address." }
        require(password.length >= 4) { "Password must be at least 4 characters." }
        if (cleanEmail in accountsByEmail) throw IllegalArgumentException("An account with this email already exists.")

        val salt = ByteArray(16).also { random.nextBytes(it) }
        val hash = pbkdf2(password, salt)
        val userId = "usr_${UUID.randomUUID().toString().take(8)}"
        val record = AccountRecord(
            userId = userId,
            displayName = displayName.trim(),
            email = cleanEmail,
            role = role,
            saltBase64 = Base64.getEncoder().encodeToString(salt),
            passwordHashBase64 = Base64.getEncoder().encodeToString(hash)
        )
        accountsByEmail[cleanEmail] = record
        accountsById[userId] = record
        val token = issueToken(userId)
        return AuthResult(token, record.toUser())
    }

    @Synchronized
    fun login(email: String, password: String): AuthResult {
        val cleanEmail = email.trim().lowercase()
        val record = accountsByEmail[cleanEmail] ?: throw SecurityException("Invalid email or password.")
        val salt = Base64.getDecoder().decode(record.saltBase64)
        val expected = Base64.getDecoder().decode(record.passwordHashBase64)
        val actual = pbkdf2(password, salt)
        if (!expected.contentEquals(actual)) throw SecurityException("Invalid email or password.")
        return AuthResult(issueToken(record.userId), record.toUser())
    }

    @Synchronized
    fun authenticateToken(token: String?): User {
        if (token.isNullOrBlank()) throw SecurityException("Authentication required.")
        val userId = tokens[token] ?: throw SecurityException("Session expired or invalid.")
        return accountsById[userId]?.toUser() ?: throw SecurityException("Account not found.")
    }

    @Synchronized
    fun createPairingCode(parentId: String): PairingCode {
        val parent = accountsById[parentId] ?: throw SecurityException("Parent account not found.")
        if (parent.role != Role.PARENT) throw SecurityException("Only parent accounts can generate pairing codes.")
        val now = clock()
        pairingCodes.entries.removeIf { !it.value.isValid(now) }
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val code = (1..6).map { chars[random.nextInt(chars.length)] }.joinToString("")
        val pairing = PairingCode(code, parent.userId, parent.displayName, now, now + PairingCode.TTL_MS, false)
        pairingCodes[code] = pairing
        return pairing
    }

    @Synchronized
    fun previewPairingCode(code: String): PairingCode {
        val normalized = code.trim().uppercase()
        val entry = pairingCodes[normalized] ?: throw IllegalArgumentException("Pairing code not found.")
        if (!entry.isValid(clock())) throw IllegalStateException("Pairing code expired or already used.")
        return entry
    }

    @Synchronized
    fun confirmPairing(code: String, studentId: String, deviceId: String, deviceName: String): FamilyLink {
        val student = accountsById[studentId] ?: throw SecurityException("Student account not found.")
        if (student.role != Role.STUDENT) throw SecurityException("Only student devices can confirm pairing.")
        val normalized = code.trim().uppercase()
        val entry = pairingCodes[normalized] ?: throw IllegalArgumentException("Invalid pairing code.")
        val now = clock()
        if (!entry.isValid(now)) throw IllegalStateException("Pairing code expired or already used.")
        requireDeviceOwner(deviceId, studentId)
        entry.used = true
        // Supersede any older active link for this child device cleanly
        links.values.filter { it.deviceId == deviceId && it.active }.forEach { old ->
            old.revoke(now)
            expirePendingForLink(old.linkId)
        }
        val link = FamilyLink(
            linkId = "lnk_${UUID.randomUUID().toString().take(8)}",
            parentId = entry.parentId,
            parentName = entry.parentName,
            deviceId = deviceId,
            deviceName = deviceName.ifBlank { "Student Phone" },
            studentId = studentId,
            active = true,
            linkedAt = now
        )
        links[link.linkId] = link
        return link
    }

    @Synchronized
    fun unlinkDevice(parentId: String, linkId: String): FamilyLink {
        val link = links[linkId] ?: throw IllegalArgumentException("Family link not found.")
        if (!link.authorize(parentId)) throw SecurityException("Not authorized to unlink this device.")
        val now = clock()
        link.revoke(now)
        expirePendingForLink(linkId)
        pendingRevocations.getOrPut(link.deviceId) { mutableListOf() }.add(linkId)
        return link
    }

    private fun expirePendingForLink(linkId: String) {
        val iter = rulesByKey.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.linkId == linkId && entry.value.ackStatus == AckStatus.PENDING) {
                iter.remove()
            }
        }
    }

    @Synchronized
    fun getLinksForParent(parentId: String): List<FamilyLink> =
        links.values.filter { it.authorize(parentId) }

    @Synchronized
    fun getActiveLinkForStudent(studentId: String, deviceId: String? = null): FamilyLink? =
        links.values.firstOrNull { it.active && it.studentId == studentId && (deviceId == null || it.deviceId == deviceId) }

    @Synchronized
    fun uploadUsage(
        studentId: String,
        deviceId: String,
        perAppSpans: Map<String, List<Span>>,
        allActivitySpans: List<Span>,
        installedApps: List<InstalledAppInfo>
    ): Long {
        val student = accountsById[studentId] ?: throw SecurityException("Unknown student.")
        if (student.role != Role.STUDENT) throw SecurityException("Only student devices can upload device usage.")
        requireDeviceOwner(deviceId, studentId)
        val now = clock()
        val retentionCutoff = now - 14 * 86_400_000L
        val existingAppMap = perDeviceAppSpans.getOrPut(deviceId) { linkedMapOf() }
        perAppSpans.forEach { (appId, incoming) ->
            if (!ProtectedApps.isProtected(appId)) {
                existingAppMap[appId] = Intervals.clip(
                    Intervals.merge((existingAppMap[appId] ?: emptyList()) + incoming),
                    retentionCutoff, now
                )
            }
        }
        perDeviceAllSpans[deviceId] = Intervals.clip(
            Intervals.merge((perDeviceAllSpans[deviceId] ?: emptyList()) + allActivitySpans),
            retentionCutoff, now
        )
        if (installedApps.isNotEmpty()) {
            perDeviceApps[deviceId] = installedApps.filter { ProtectedApps.isEligible(it.appId) }
        }
        perDeviceLastSync[deviceId] = now
        return now
    }

    @Synchronized
    fun getEligibleApps(requesterId: String, deviceId: String): List<InstalledAppInfo> {
        authorizeDeviceRead(requesterId, deviceId)
        return perDeviceApps[deviceId] ?: emptyList()
    }

    @Synchronized
    fun getDailyReport(requesterId: String, deviceId: String, date: LocalDate, zone: ZoneId): DailyUsageReport {
        authorizeDeviceRead(requesterId, deviceId)
        val dayStartMs = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEndMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val appMap = perDeviceAppSpans[deviceId] ?: emptyMap()
        val perAppMs = linkedMapOf<String, Long>()
        appMap.forEach { (appId, spans) ->
            val duration = Intervals.duration(Intervals.clip(spans, dayStartMs, dayEndMs))
            if (duration > 0L) perAppMs[appId] = duration
        }
        return DailyUsageReport(
            date = date,
            perAppMs = perAppMs,
            totalMs = perAppMs.values.sum(),
            lastSyncTime = perDeviceLastSync[deviceId] ?: 0L
        )
    }

    @Synchronized
    fun getWeeklyReport(requesterId: String, deviceId: String, endDate: LocalDate, zone: ZoneId): WeeklyReport {
        authorizeDeviceRead(requesterId, deviceId)
        val dailyTotals = linkedMapOf<LocalDate, Long>()
        for (offset in 6 downTo 0) {
            val d = endDate.minusDays(offset.toLong())
            val start = d.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val appMap = perDeviceAppSpans[deviceId] ?: emptyMap()
            val dayTotal = appMap.values.sumOf { spans -> Intervals.duration(Intervals.clip(spans, start, end)) }
            dailyTotals[d] = dayTotal
        }
        val sleep = SleepEstimator.estimate(perDeviceAllSpans[deviceId] ?: emptyList(), endDate, zone)
        return WeeklyReport(
            endDate = endDate,
            dailyTotalsMs = dailyTotals,
            totalMs = dailyTotals.values.sum(),
            sleepEstimate = sleep,
            lastSyncTime = perDeviceLastSync[deviceId] ?: 0L
        )
    }

    @Synchronized
    fun setRule(
        parentId: String,
        linkId: String,
        appId: String,
        appName: String,
        state: RuleState,
        extraProtected: Set<String> = emptySet()
    ): AppRule {
        val link = links[linkId] ?: throw IllegalArgumentException("Family link not found.")
        if (!link.authorize(parentId)) throw SecurityException("Cross-family or inactive link request rejected.")
        if (ProtectedApps.isProtected(appId, extraProtected)) {
            throw IllegalArgumentException("Essential calling, emergency, and device-management apps cannot be restricted.")
        }
        latestRevision++
        val rule = AppRule(
            linkId = link.linkId,
            deviceId = link.deviceId,
            appId = appId,
            appName = appName.ifBlank { appId },
            desiredState = state,
            revision = latestRevision,
            updatedAt = clock(),
            ackStatus = AckStatus.PENDING,
            ackReason = null,
            lastConfirmedAt = null
        )
        rulesByKey["${link.linkId}::$appId"] = rule
        return rule
    }

    @Synchronized
    fun getRulesForParent(parentId: String, linkId: String): List<AppRule> {
        val link = links[linkId] ?: throw IllegalArgumentException("Family link not found.")
        if (!link.authorize(parentId)) throw SecurityException("Cross-family or inactive link request rejected.")
        return rulesByKey.values.filter { it.linkId == linkId }
    }

    @Synchronized
    fun pollDeviceSync(studentId: String, deviceId: String): DeviceSyncPayload {
        val student = accountsById[studentId] ?: throw SecurityException("Unknown student.")
        if (student.role != Role.STUDENT) throw SecurityException("Only student devices can poll sync.")
        requireDeviceOwner(deviceId, studentId)
        val now = clock()
        perDeviceLastSync[deviceId] = now
        val activeLink = links.values.firstOrNull { it.active && it.deviceId == deviceId && it.studentId == studentId }
        val revoked = pendingRevocations.remove(deviceId)?.toList() ?: emptyList()
        val activeRules = if (activeLink != null) {
            rulesByKey.values.filter { it.linkId == activeLink.linkId }
        } else {
            emptyList()
        }
        return DeviceSyncPayload(activeLink, revoked, activeRules, now)
    }

    @Synchronized
    fun acknowledgeRule(studentId: String, receipt: AckReceipt): Boolean {
        val link = links[receipt.linkId] ?: return false
        if (!link.active || link.studentId != studentId || link.deviceId != receipt.deviceId) return false
        val rule = rulesByKey["${receipt.linkId}::${receipt.appId}"] ?: return false
        return rule.acknowledge(receipt.revision, receipt.status, receipt.reason, receipt.timestamp)
    }

    private fun authorizeDeviceRead(requesterId: String, deviceId: String) {
        val account = accountsById[requesterId] ?: throw SecurityException("Unauthorized user.")
        if (account.role == Role.STUDENT) {
            val linkedToOther = links.values.any { it.active && it.deviceId == deviceId && it.studentId != requesterId }
            if (linkedToOther) throw SecurityException("Device belongs to another student.")
            return
        }
        val authorized = links.values.any { it.deviceId == deviceId && it.authorize(requesterId) }
        if (!authorized) throw SecurityException("Cross-family or unlinked device access rejected.")
    }

    private fun requireDeviceOwner(deviceId: String, studentId: String) {
        val owner = deviceOwners[deviceId]
        if (owner != null && owner != studentId) {
            throw SecurityException("Device belongs to another student.")
        }
        deviceOwners[deviceId] = studentId
    }

    private fun issueToken(userId: String): String {
        val bytes = ByteArray(24).also { random.nextBytes(it) }
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        tokens[token] = userId
        return token
    }

    private fun pbkdf2(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, 10_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    @Synchronized
    fun serializeState(): String {
        val root = linkedMapOf<String, Any?>(
            "latestRevision" to latestRevision,
            "accounts" to accountsById.values.map {
                linkedMapOf(
                    "userId" to it.userId, "displayName" to it.displayName,
                    "email" to it.email, "role" to it.role.name,
                    "salt" to it.saltBase64, "hash" to it.passwordHashBase64
                )
            },
            "tokens" to tokens,
            "pairingCodes" to pairingCodes.values.map {
                linkedMapOf(
                    "code" to it.code, "parentId" to it.parentId, "parentName" to it.parentName,
                    "createdAt" to it.createdAt, "expiresAt" to it.expiresAt, "used" to it.used
                )
            },
            "links" to links.values.map {
                linkedMapOf(
                    "linkId" to it.linkId, "parentId" to it.parentId, "parentName" to it.parentName,
                    "deviceId" to it.deviceId, "deviceName" to it.deviceName, "studentId" to it.studentId,
                    "active" to it.active, "linkedAt" to it.linkedAt, "revokedAt" to it.revokedAt
                )
            },
            "pendingRevocations" to pendingRevocations,
            "rules" to rulesByKey.values.map { it.toMap() },
            "perDeviceAppSpans" to perDeviceAppSpans.mapValues { (_, appMap) ->
                appMap.mapValues { (_, spans) -> spans.map { listOf(it.start, it.end) } }
            },
            "perDeviceAllSpans" to perDeviceAllSpans.mapValues { (_, spans) ->
                spans.map { listOf(it.start, it.end) }
            },
            "perDeviceApps" to perDeviceApps.mapValues { (_, list) ->
                list.map { linkedMapOf("appId" to it.appId, "appName" to it.appName) }
            },
            "perDeviceLastSync" to perDeviceLastSync,
            "deviceOwners" to deviceOwners
        )
        return MiniJson.stringify(root)
    }

    @Synchronized
    fun restoreState(json: String) {
        if (json.isBlank()) return
        val root = MiniJson.parseObject(json)
        latestRevision = root.num("latestRevision") ?: 0L
        accountsByEmail.clear(); accountsById.clear()
        root["accounts"].asArr().forEach { item ->
            val m = item.asObj()
            val rec = AccountRecord(
                m.reqStr("userId"), m.reqStr("displayName"), m.reqStr("email"),
                Role.valueOf(m.reqStr("role")), m.reqStr("salt"), m.reqStr("hash")
            )
            accountsByEmail[rec.email] = rec
            accountsById[rec.userId] = rec
        }
        tokens.clear()
        root["tokens"].asObj().forEach { (k, v) -> if (v is String) tokens[k] = v }
        pairingCodes.clear()
        root["pairingCodes"].asArr().forEach { item ->
            val m = item.asObj()
            val pc = PairingCode(
                m.reqStr("code"), m.reqStr("parentId"), m.reqStr("parentName"),
                m.num("createdAt") ?: 0L, m.num("expiresAt") ?: 0L, m.bool("used") ?: false
            )
            pairingCodes[pc.code] = pc
        }
        links.clear()
        root["links"].asArr().forEach { item ->
            val m = item.asObj()
            val link = FamilyLink(
                m.reqStr("linkId"), m.reqStr("parentId"), m.reqStr("parentName"),
                m.reqStr("deviceId"), m.reqStr("deviceName"), m.reqStr("studentId"),
                m.bool("active") ?: true, m.num("linkedAt") ?: 0L, m.num("revokedAt")
            )
            links[link.linkId] = link
        }
        pendingRevocations.clear()
        root["pendingRevocations"].asObj().forEach { (dev, list) ->
            pendingRevocations[dev] = list.asArr().mapNotNull { it as? String }.toMutableList()
        }
        rulesByKey.clear()
        root["rules"].asArr().forEach { item ->
            val r = AppRule.fromMap(item.asObj())
            rulesByKey["${r.linkId}::${r.appId}"] = r
        }
        perDeviceAppSpans.clear()
        root["perDeviceAppSpans"].asObj().forEach { (dev, appsObj) ->
            val map = linkedMapOf<String, List<Span>>()
            appsObj.asObj().forEach { (appId, spanArr) ->
                map[appId] = spanArr.asArr().map { pair ->
                    val p = pair.asArr()
                    Span((p[0] as Number).toLong(), (p[1] as Number).toLong())
                }
            }
            perDeviceAppSpans[dev] = map
        }
        perDeviceAllSpans.clear()
        root["perDeviceAllSpans"].asObj().forEach { (dev, spanArr) ->
            perDeviceAllSpans[dev] = spanArr.asArr().map { pair ->
                val p = pair.asArr()
                Span((p[0] as Number).toLong(), (p[1] as Number).toLong())
            }
        }
        perDeviceApps.clear()
        root["perDeviceApps"].asObj().forEach { (dev, appsArr) ->
            perDeviceApps[dev] = appsArr.asArr().map {
                val m = it.asObj()
                InstalledAppInfo(m.reqStr("appId"), m.reqStr("appName"))
            }
        }
        perDeviceLastSync.clear()
        root["perDeviceLastSync"].asObj().forEach { (dev, ts) ->
            if (ts is Number) perDeviceLastSync[dev] = ts.toLong()
        }
        deviceOwners.clear()
        root["deviceOwners"].asObj().forEach { (dev, owner) ->
            if (owner is String) deviceOwners[dev] = owner
        }
    }
}
