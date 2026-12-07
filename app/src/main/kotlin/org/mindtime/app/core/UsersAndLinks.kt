package org.mindtime.app.core

import java.time.LocalDate

enum class Role { PARENT, STUDENT }

/** Context passed to User.dashboard() for polymorphic role-specific rendering. */
data class DashboardContext(
    val links: List<FamilyLink>,
    val selectedDeviceId: String?,
    val dailyReport: DailyUsageReport?,
    val weeklyReport: WeeklyReport?,
    val rules: List<AppRule>,
    val focusSession: FocusSession?,
    val permissionState: PermissionState?,
    val warnings: List<WarningSignal> = emptyList(),
    val now: Long = System.currentTimeMillis()
)

sealed class DashboardModel {
    data class ParentDashboard(
        val parentName: String,
        val activeLinks: List<FamilyLink>,
        val selectedLink: FamilyLink?,
        val dailyReport: DailyUsageReport?,
        val weeklyReport: WeeklyReport?,
        val rules: List<AppRule>
    ) : DashboardModel()

    data class StudentDashboard(
        val studentName: String,
        val activeLink: FamilyLink?,
        val dailyReport: DailyUsageReport?,
        val weeklyReport: WeeklyReport?,
        val activeParentRules: List<AppRule>,
        val focusSession: FocusSession?,
        val permissionState: PermissionState?,
        val warnings: List<WarningSignal>
    ) : DashboardModel()
}

/** Base class for MindTime users; Parent and Student inherit identity and specialize dashboard(). */
abstract class User(
    val userId: String,
    val displayName: String,
    val email: String,
    val role: Role
) {
    abstract fun dashboard(context: DashboardContext): DashboardModel
}

class Parent(
    userId: String,
    displayName: String,
    email: String
) : User(userId, displayName, email, Role.PARENT) {
    override fun dashboard(context: DashboardContext): DashboardModel {
        val activeLinks = context.links.filter { it.authorize(userId) }
        val selected = activeLinks.find { it.deviceId == context.selectedDeviceId } ?: activeLinks.firstOrNull()
        val scopedRules = if (selected != null) context.rules.filter { it.linkId == selected.linkId } else emptyList()
        return DashboardModel.ParentDashboard(
            parentName = displayName,
            activeLinks = activeLinks,
            selectedLink = selected,
            dailyReport = if (selected != null) context.dailyReport else null,
            weeklyReport = if (selected != null) context.weeklyReport else null,
            rules = scopedRules
        )
    }
}

class Student(
    userId: String,
    displayName: String,
    email: String
) : User(userId, displayName, email, Role.STUDENT) {
    override fun dashboard(context: DashboardContext): DashboardModel {
        val activeLink = context.links.firstOrNull { it.active && it.studentId == userId }
        val activeBlocks = context.rules.filter {
            (activeLink == null || it.linkId == activeLink.linkId) && it.desiredState == RuleState.BLOCK
        }
        return DashboardModel.StudentDashboard(
            studentName = displayName,
            activeLink = activeLink,
            dailyReport = context.dailyReport,
            weeklyReport = context.weeklyReport,
            activeParentRules = activeBlocks,
            focusSession = context.focusSession?.takeIf { it.isActive(context.now) },
            permissionState = context.permissionState,
            warnings = context.warnings
        )
    }
}

/** Single-use pairing code expiring after 10 minutes (FR-02). */
data class PairingCode(
    val code: String,
    val parentId: String,
    val parentName: String,
    val createdAt: Long,
    val expiresAt: Long,
    var used: Boolean = false
) {
    companion object {
        const val TTL_MS = 10 * 60_000L
    }

    fun isValid(now: Long): Boolean = !used && now <= expiresAt
}

/** Scopes report access and app rules to one parent and one child device (NFR-01, FR-10). */
class FamilyLink(
    val linkId: String,
    val parentId: String,
    val parentName: String,
    val deviceId: String,
    val deviceName: String,
    val studentId: String,
    var active: Boolean = true,
    val linkedAt: Long,
    var revokedAt: Long? = null
) {
    fun authorize(requesterParentId: String): Boolean = active && parentId == requesterParentId

    fun revoke(now: Long) {
        active = false
        revokedAt = now
    }
}
