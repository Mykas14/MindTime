import org.mindtime.app.core.*
import org.mindtime.server.MindTimeServer
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private var passed = 0
private fun test(name: String, block: () -> Unit) {
    try {
        block(); passed++; println("PASS: $name")
    } catch (error: Throwable) {
        throw AssertionError("FAIL: $name -> ${error.message}", error)
    }
}

private fun <T> eq(expected: T, actual: T) {
    check(expected == actual) { "Expected <$expected>, got <$actual>" }
}

private class FakeEnforcer(var capable: Boolean = true) : PolicyEnforcer {
    var lastBlocked: Map<String, String> = emptyMap()
    override fun hasEnforcementCapability(): Boolean = capable
    override fun capabilityFailureReason(): String? = if (capable) null else "Accessibility access revoked"
    override fun onEffectiveBlocksChanged(blockedApps: Map<String, String>) { lastBlocked = blockedApps }
}

private fun httpJson(
    baseUrl: String,
    method: String,
    path: String,
    token: String? = null,
    body: Map<String, Any?>? = null
): Pair<Int, Map<String, Any?>> {
    val conn = (URI.create("$baseUrl$path").toURL().openConnection() as HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = 4_000
        readTimeout = 5_000
        if (token != null) setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            outputStream.use { it.write(MiniJson.stringify(body).toByteArray(StandardCharsets.UTF_8)) }
        }
    }
    val code = conn.responseCode
    val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
    val raw = stream.readBytes().toString(StandardCharsets.UTF_8)
    return code to MiniJson.parseObject(raw)
}

fun main() {
    val zone = ZoneId.of("Asia/Manila")
    var fakeNow = Instant.parse("2026-12-07T10:00:00Z").toEpochMilli()

    // Core interval & multi-app replay invariants (ported & extended from V1.0)
    test("Interval merge, subtract, clip, and observationSpan") {
        eq(100L, Intervals.duration(listOf(Span(0, 60), Span(30, 100), Span(0, 60))))
        eq(listOf(Span(0, 20), Span(40, 100)), Intervals.subtract(listOf(Span(0, 100)), listOf(Span(20, 40))))
        eq(Span(1000, 1500), observationSpan(1000, 1500, 500, 1000))
        eq(null, observationSpan(1000, 500, 500, 1000))
        eq(null, observationSpan(1000, 86_401_000, 500, 1000))
    }

    test("Multi-app replay tracks separate apps and excludes protected packages") {
        val events = listOf(
            AppEvent(100, EventKind.RESUME, "com.example.video"),
            AppEvent(700, EventKind.RESUME, "com.android.dialer"),
            AppEvent(1000, EventKind.RESUME, "com.example.game"),
            AppEvent(1500, EventKind.SCREEN_OFF)
        )
        val replay = AppUsageReplay.replayPerApp(events, 0, 2000, ProtectedApps.STATIC_PROTECTED)
        eq(600L, Intervals.duration(replay.perAppSpans["com.example.video"] ?: emptyList()))
        eq(500L, Intervals.duration(replay.perAppSpans["com.example.game"] ?: emptyList()))
        check("com.android.dialer" !in replay.perAppSpans)
        eq(1400L, Intervals.duration(replay.allActiveSpans))
    }

    // OOP Principles
    test("Polymorphic User.dashboard() renders distinct Parent and Student views") {
        val parent: User = Parent("p1", "Mom", "mom@example.com")
        val student: User = Student("s1", "Alex", "alex@example.com")
        val link = FamilyLink("l1", "p1", "Mom", "d1", "Pixel", "s1", true, 1000L)
        val ctx = DashboardContext(listOf(link), "d1", null, null, emptyList(), null, null, now = 2000L)
        check(parent.dashboard(ctx) is DashboardModel.ParentDashboard)
        check(student.dashboard(ctx) is DashboardModel.StudentDashboard)
    }

    // AC-01: Pairing, single-use, 10-min expiry, cross-family rejection (FR-02, NFR-01)
    test("AC-01: Valid pairing succeeds, reuse/expiry fails, cross-family access rejected") {
        val svc = PolicyService { fakeNow }
        val mom = svc.register("Mom", "mom@test.com", "pass123", Role.PARENT).user
        val stranger = svc.register("Stranger", "other@test.com", "pass123", Role.PARENT).user
        val alex = svc.register("Alex", "alex@test.com", "pass123", Role.STUDENT).user

        val code = svc.createPairingCode(mom.userId)
        val preview = svc.previewPairingCode(code.code)
        eq("Mom", preview.parentName)

        val link = svc.confirmPairing(code.code, alex.userId, "dev-alex", "Alex Phone")
        check(link.active)

        // Reuse fails
        check(runCatching { svc.confirmPairing(code.code, alex.userId, "dev-2", "Other") }.isFailure)

        // Expired code (>10 min) fails
        val code2 = svc.createPairingCode(mom.userId)
        fakeNow += PairingCode.TTL_MS + 1_000L
        check(runCatching { svc.confirmPairing(code2.code, alex.userId, "dev-alex", "Alex Phone") }.isFailure)

        // Cross-family read & rule write rejected even with valid deviceId / linkId
        check(runCatching { svc.getDailyReport(stranger.userId, "dev-alex", LocalDate.now(zone), zone) }.isFailure)
        check(runCatching { svc.setRule(stranger.userId, link.linkId, "com.example.app", "TestApp", RuleState.BLOCK) }.isFailure)
    }

    // AC-02: Per-app daily report + idempotent re-upload (FR-03, NFR-06)
    test("AC-02: 12m + 8m = 20m daily total and duplicate uploads remain 20m") {
        val svc = PolicyService { fakeNow }
        val mom = svc.register("Mom", "mom2@test.com", "pass123", Role.PARENT).user
        val alex = svc.register("Alex", "alex2@test.com", "pass123", Role.STUDENT).user
        val code = svc.createPairingCode(mom.userId)
        svc.confirmPairing(code.code, alex.userId, "dev-2", "Alex Phone")

        val today = LocalDate.of(2026, 12, 7)
        val base = today.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val spans = mapOf(
            "com.app.a" to listOf(Span(base, base + 12 * 60_000L)),
            "com.app.b" to listOf(Span(base + 15 * 60_000L, base + 23 * 60_000L))
        )
        svc.uploadUsage(alex.userId, "dev-2", spans, spans.values.flatten(), listOf(
            InstalledAppInfo("com.app.a", "App A"), InstalledAppInfo("com.app.b", "App B")
        ))
        // Duplicate re-upload
        svc.uploadUsage(alex.userId, "dev-2", spans, spans.values.flatten(), emptyList())

        val rep = svc.getDailyReport(mom.userId, "dev-2", today, zone)
        eq(12 * 60_000L, rep.perAppMs["com.app.a"])
        eq(8 * 60_000L, rep.perAppMs["com.app.b"])
        eq(20 * 60_000L, rep.totalMs)
    }

    // AC-03: Block app -> Applied -> blocked; unrelated allowed; unblock restores access
    test("AC-03: Parent block applies selectively and unblock restores access") {
        val svc = PolicyService { fakeNow }
        val mom = svc.register("Mom", "mom3@test.com", "pass123", Role.PARENT).user
        val alex = svc.register("Alex", "alex3@test.com", "pass123", Role.STUDENT).user
        val link = svc.confirmPairing(svc.createPairingCode(mom.userId).code, alex.userId, "dev-3", "Phone")

        val enforcer = FakeEnforcer(capable = true)
        val agent = PolicyAgent(enforcer)
        agent.setLinkMetadata(link.linkId, link.parentName)

        val blockRule = svc.setRule(mom.userId, link.linkId, "com.social.app", "SocialApp", RuleState.BLOCK)
        eq(AckStatus.PENDING, blockRule.ackStatus)

        val sync1 = svc.pollDeviceSync(alex.userId, "dev-3")
        val receipt1 = agent.apply(sync1.rules.single(), fakeNow)
        eq(AckStatus.APPLIED, receipt1.status)
        check(svc.acknowledgeRule(alex.userId, receipt1))

        check(agent.effectiveBlockReason("com.social.app", fakeNow) != null)
        eq(null, agent.effectiveBlockReason("com.other.app", fakeNow))

        // Unblock restores access
        svc.setRule(mom.userId, link.linkId, "com.social.app", "SocialApp", RuleState.ALLOW)
        val sync2 = svc.pollDeviceSync(alex.userId, "dev-3")
        val receipt2 = agent.apply(sync2.rules.single(), fakeNow)
        eq(AckStatus.APPLIED, receipt2.status)
        eq(null, agent.effectiveBlockReason("com.social.app", fakeNow))
    }

    // AC-04: Offline device -> Pending -> reconnect applies latest revision, stale delivery ignored
    test("AC-04: Pending while offline, latest revision wins on reconnect, stale ignored") {
        val svc = PolicyService { fakeNow }
        val mom = svc.register("Mom", "mom4@test.com", "pass123", Role.PARENT).user
        val alex = svc.register("Alex", "alex4@test.com", "pass123", Role.STUDENT).user
        val link = svc.confirmPairing(svc.createPairingCode(mom.userId).code, alex.userId, "dev-4", "Phone")

        val staleBlock = svc.setRule(mom.userId, link.linkId, "com.game.app", "Game", RuleState.BLOCK)
        eq(AckStatus.PENDING, staleBlock.ackStatus)
        val latestAllow = svc.setRule(mom.userId, link.linkId, "com.game.app", "Game", RuleState.ALLOW)
        eq(AckStatus.PENDING, latestAllow.ackStatus)
        check(latestAllow.revision > staleBlock.revision)

        val agent = PolicyAgent(FakeEnforcer(true))
        val syncedRule = svc.pollDeviceSync(alex.userId, "dev-4").rules.single()
        eq(latestAllow.revision, syncedRule.revision)
        val receiptLatest = agent.apply(syncedRule, fakeNow)
        eq(AckStatus.APPLIED, receiptLatest.status)
        check(svc.acknowledgeRule(alex.userId, receiptLatest))

        // Attempting to apply or acknowledge older revision has no effect
        val staleReceipt = agent.apply(staleBlock, fakeNow)
        eq(latestAllow.revision, staleReceipt.revision)
        eq(null, agent.effectiveBlockReason("com.game.app", fakeNow))
        check(!svc.acknowledgeRule(alex.userId, AckReceipt(link.linkId, "dev-4", "com.game.app", staleBlock.revision, AckStatus.APPLIED, null, fakeNow)))
    }

    // AC-05: Revoked enforcement -> Action required; protected apps ineligible
    test("AC-05: Revoked enforcement reports Action required and protected apps are rejected") {
        val svc = PolicyService { fakeNow }
        val mom = svc.register("Mom", "mom5@test.com", "pass123", Role.PARENT).user
        val alex = svc.register("Alex", "alex5@test.com", "pass123", Role.STUDENT).user
        val link = svc.confirmPairing(svc.createPairingCode(mom.userId).code, alex.userId, "dev-5", "Phone")

        check(runCatching { svc.setRule(mom.userId, link.linkId, "com.android.dialer", "Phone", RuleState.BLOCK) }.isFailure)
        check(!ProtectedApps.isEligible("com.android.settings"))
        check(!ProtectedApps.isEligible("org.mindtime.app"))

        val rule = svc.setRule(mom.userId, link.linkId, "com.video.app", "Video", RuleState.BLOCK)
        val agent = PolicyAgent(FakeEnforcer(capable = false))
        val receipt = agent.apply(rule, fakeNow)
        eq(AckStatus.ACTION_REQUIRED, receipt.status)
        check(!receipt.reason.isNullOrBlank())
        svc.acknowledgeRule(alex.userId, receipt)
        eq(AckStatus.ACTION_REQUIRED, svc.getRulesForParent(mom.userId, link.linkId).single().ackStatus)

        val perms = PermissionState(usageAccess = true, enforcementAccess = false, microphone = false,
            lightSensorAvailable = true, soundWarningEnabled = true, brightnessWarningEnabled = true)
        val disabled = perms.disabledFeatures()
        check(disabled.any { it.contains("Accessibility") })
        check(disabled.any { it.contains("Microphone") })
    }

    // AC-06: Focus session expiry preserves parent block; missing overnight data -> Unavailable
    test("AC-06: Focus expiry keeps parent block and missing overnight data labels sleep Unavailable") {
        val agent = PolicyAgent(FakeEnforcer(true))
        agent.setLinkMetadata("l6", "Mom")
        agent.apply(AppRule("l6", "d6", "com.parent.blocked", "ParentBlocked", RuleState.BLOCK, 1L, fakeNow), fakeNow)
        agent.setFocusSession(FocusSession("fs1", setOf("com.focus.only"), fakeNow, fakeNow + 60_000L), fakeNow)

        check(agent.effectiveBlockReason("com.parent.blocked", fakeNow) != null)
        check(agent.effectiveBlockReason("com.focus.only", fakeNow) != null)

        // Focus session ends
        val afterExpiry = fakeNow + 65_000L
        check(agent.effectiveBlockReason("com.parent.blocked", afterExpiry) != null)
        eq(null, agent.effectiveBlockReason("com.focus.only", afterExpiry))

        // Insufficient overnight data -> Unavailable
        val sleepMissing = SleepEstimator.estimate(emptyList(), LocalDate.of(2026, 12, 7), zone)
        eq(false, sleepMissing.available)
        check(sleepMissing.label.startsWith("Unavailable"))

        // Valid overnight gap -> Available
        val wakeDate = LocalDate.of(2026, 12, 7)
        val evening = wakeDate.minusDays(1).atTime(22, 30).atZone(zone).toInstant().toEpochMilli()
        val morning = wakeDate.atTime(6, 30).atZone(zone).toInstant().toEpochMilli()
        val sleepValid = SleepEstimator.estimate(listOf(Span(evening - 60_000L, evening), Span(morning, morning + 60_000L)), wakeDate, zone)
        eq(true, sleepValid.available)
        eq(8 * 3_600_000L, sleepValid.durationMs)
    }

    // AC-07: Unlink revokes access immediately, expires pending rules, clears child link rules
    test("AC-07: Unlinking revokes parent access, expires pending commands, and clears rules on sync") {
        val svc = PolicyService { fakeNow }
        val mom = svc.register("Mom", "mom7@test.com", "pass123", Role.PARENT).user
        val alex = svc.register("Alex", "alex7@test.com", "pass123", Role.STUDENT).user
        val link = svc.confirmPairing(svc.createPairingCode(mom.userId).code, alex.userId, "dev-7", "Phone")

        val agent = PolicyAgent(FakeEnforcer(true))
        agent.setLinkMetadata(link.linkId, link.parentName)
        val appliedRule = svc.setRule(mom.userId, link.linkId, "com.app.x", "AppX", RuleState.BLOCK)
        val receipt = agent.apply(appliedRule, fakeNow)
        svc.acknowledgeRule(alex.userId, receipt)
        // Also queue a pending rule that was not synced before unlink
        svc.setRule(mom.userId, link.linkId, "com.app.y", "AppY", RuleState.BLOCK)

        // Student also has an active focus session that should survive unlink
        agent.setFocusSession(FocusSession("fs7", setOf("com.focus.app"), fakeNow, fakeNow + 600_000L), fakeNow)

        svc.unlinkDevice(mom.userId, link.linkId)

        // Immediate revocation for former parent
        check(runCatching { svc.getDailyReport(mom.userId, "dev-7", LocalDate.now(zone), zone) }.isFailure)
        check(runCatching { svc.setRule(mom.userId, link.linkId, "com.app.z", "AppZ", RuleState.BLOCK) }.isFailure)
        check(runCatching { svc.getRulesForParent(mom.userId, link.linkId) }.isFailure)

        // Child reconnect clears rules from revoked link while keeping student focus session
        val sync = svc.pollDeviceSync(alex.userId, "dev-7")
        eq(null, sync.activeLink)
        check(link.linkId in sync.revokedLinkIds)
        eq(0, sync.rules.size)
        sync.revokedLinkIds.forEach { agent.clearLinkRules(it, fakeNow) }
        eq(null, agent.effectiveBlockReason("com.app.x", fakeNow))
        check(agent.effectiveBlockReason("com.focus.app", fakeNow) != null)
    }

    // FR-05: Wellbeing warnings respect permissions and thresholds
    test("FR-05: Monitor triggers scroll, brightness, and sound warnings only when permitted") {
        val m = Monitor(scrollThresholdMinutes = 15, maxAmbientLux = 20f, maxSoundDb = 70.0)
        val deniedPerms = PermissionState(true, true, microphone = false, lightSensorAvailable = false,
            soundWarningEnabled = true, brightnessWarningEnabled = true)
        val s1 = m.evaluateWarnings(16 * 60_000L, 5f, 85.0, deniedPerms)
        eq(listOf("SCROLL"), s1.map { it.kind })

        val grantedPerms = deniedPerms.copy(microphone = true, lightSensorAvailable = true)
        val s2 = m.evaluateWarnings(16 * 60_000L, 5f, 85.0, grantedPerms)
        eq(listOf("SCROLL", "BRIGHTNESS", "SOUND"), s2.map { it.kind })
    }

    // NFR-04 & Live Server Integration: 100 online trials against MindTimeServer < 10s each
    test("Live MindTimeServer E2E & NFR-04: 100 online rule changes confirmed < 10s") {
        val srv = MindTimeServer(port = 0, stateFile = null)
        srv.start()
        val baseUrl = "http://127.0.0.1:${srv.actualPort}"
        try {
            val (c1, pReg) = httpJson(baseUrl, "POST", "/api/auth/register", body = mapOf(
                "displayName" to "ParentHTTP", "email" to "phttp@test.com", "password" to "secret", "role" to "PARENT"
            ))
            eq(200, c1)
            val pToken = pReg.reqStr("token")

            val (c2, sReg) = httpJson(baseUrl, "POST", "/api/auth/register", body = mapOf(
                "displayName" to "StudentHTTP", "email" to "shttp@test.com", "password" to "secret", "role" to "STUDENT"
            ))
            eq(200, c2)
            val sToken = sReg.reqStr("token")

            val (c3, codeObj) = httpJson(baseUrl, "POST", "/api/pairing/create", token = pToken, body = emptyMap())
            eq(200, c3)
            val code = codeObj.reqStr("code")

            val (c4, linkObj) = httpJson(baseUrl, "POST", "/api/pairing/confirm", token = sToken, body = mapOf(
                "code" to code, "deviceId" to "http-dev-1", "deviceName" to "TestPixel"
            ))
            eq(200, c4)
            val linkId = linkObj.reqStr("linkId")

            val agent = PolicyAgent(FakeEnforcer(true))
            var confirmedWithin10s = 0
            for (trial in 1..100) {
                val startMs = System.currentTimeMillis()
                val state = if (trial % 2 == 1) "BLOCK" else "ALLOW"
                val (rc, ruleMap) = httpJson(baseUrl, "POST", "/api/rules", token = pToken, body = mapOf(
                    "linkId" to linkId, "appId" to "com.trial.app", "appName" to "TrialApp", "state" to state
                ))
                eq(200, rc)
                val (sc, syncMap) = httpJson(baseUrl, "GET", "/api/device/sync?deviceId=http-dev-1", token = sToken)
                eq(200, sc)
                val syncedRule = AppRule.fromMap(syncMap["rules"].asArr().single().asObj())
                val receipt = agent.apply(syncedRule, System.currentTimeMillis())
                val (ac, ackMap) = httpJson(baseUrl, "POST", "/api/rules/ack", token = sToken, body = receipt.toMap())
                eq(200, ac)
                check(ackMap.bool("accepted") == true)
                val elapsed = System.currentTimeMillis() - startMs
                if (receipt.status == AckStatus.APPLIED && elapsed < 10_000L && ruleMap.num("revision") == syncedRule.revision) {
                    confirmedWithin10s++
                }
            }
            check(confirmedWithin10s >= 95) { "Expected >= 95/100 trials within 10s, got $confirmedWithin10s" }

            // Unlink over HTTP revokes access immediately
            val (uc, _) = httpJson(baseUrl, "POST", "/api/links/unlink", token = pToken, body = mapOf("linkId" to linkId))
            eq(200, uc)
            val (fc, _) = httpJson(baseUrl, "GET", "/api/reports/daily?deviceId=http-dev-1", token = pToken)
            eq(403, fc)
        } finally {
            srv.stop()
        }
    }

    // Device ownership spoofing check (NFR-01)
    test("NFR-01: Student cannot upload usage or poll sync for another student's device") {
        val svc = PolicyService { fakeNow }
        val mom = svc.register("Mom", "mom_own@test.com", "pass123", Role.PARENT).user
        val alex = svc.register("Alex", "alex_own@test.com", "pass123", Role.STUDENT).user
        val bob = svc.register("Bob", "bob_own@test.com", "pass123", Role.STUDENT).user
        val code = svc.createPairingCode(mom.userId)
        svc.confirmPairing(code.code, alex.userId, "dev-alex-owned", "Alex Phone")

        check(runCatching { svc.uploadUsage(bob.userId, "dev-alex-owned", emptyMap(), emptyList(), emptyList()) }.isFailure)
        check(runCatching { svc.pollDeviceSync(bob.userId, "dev-alex-owned") }.isFailure)
        val code2 = svc.createPairingCode(mom.userId)
        check(runCatching { svc.confirmPairing(code2.code, bob.userId, "dev-alex-owned", "Spoof") }.isFailure)
    }

    // Persistence round-trip across restarts (NFR-06)
    test("NFR-06: PolicyService and PolicyAgent persist state cleanly across restarts") {
        val tmpState = java.io.File.createTempFile("mindtime-state-", ".json")
        tmpState.deleteOnExit()
        val svc1 = PolicyService { fakeNow }
        val momAuth = svc1.register("Mom", "mom_persist@test.com", "pass123", Role.PARENT)
        val alexAuth = svc1.register("Alex", "alex_persist@test.com", "pass123", Role.STUDENT)
        val link = svc1.confirmPairing(svc1.createPairingCode(momAuth.user.userId).code, alexAuth.user.userId, "dev-p", "Pixel")
        val today = LocalDate.of(2026, 12, 7)
        val t0 = today.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        svc1.uploadUsage(alexAuth.user.userId, "dev-p", mapOf("com.app.one" to listOf(Span(t0, t0 + 300_000L))), emptyList(), emptyList())
        val rule = svc1.setRule(momAuth.user.userId, link.linkId, "com.app.one", "One", RuleState.BLOCK)

        val agent1 = PolicyAgent(FakeEnforcer(true))
        agent1.setLinkMetadata(link.linkId, link.parentName)
        val receipt = agent1.apply(rule, fakeNow)
        svc1.acknowledgeRule(alexAuth.user.userId, receipt)
        agent1.setFocusSession(FocusSession("fs-p", setOf("com.app.focus"), fakeNow, fakeNow + 600_000L), fakeNow)

        // Round-trip server state via MindTimeServer atomic persistence
        val srv1 = MindTimeServer(port = 0, stateFile = tmpState, service = svc1)
        srv1.start(); srv1.stop()

        val srv2 = MindTimeServer(port = 0, stateFile = tmpState)
        srv2.start()
        try {
            val svc2 = srv2.service
            eq(momAuth.user.userId, svc2.authenticateToken(momAuth.token).userId)
            eq(300_000L, svc2.getDailyReport(momAuth.user.userId, "dev-p", today, zone).totalMs)
            eq(AckStatus.APPLIED, svc2.getRulesForParent(momAuth.user.userId, link.linkId).single().ackStatus)
            check(runCatching { svc2.pollDeviceSync(momAuth.user.userId, "dev-p") }.isFailure)
        } finally {
            srv2.stop()
        }

        // Round-trip PolicyAgent JSON
        val agent2 = PolicyAgent(FakeEnforcer(true))
        agent2.restoreFromJson(agent1.toJson(), fakeNow)
        check(agent2.effectiveBlockReason("com.app.one", fakeNow) != null)
        check(agent2.effectiveBlockReason("com.app.focus", fakeNow) != null)
        eq(link.linkId, agent2.activeLinkId)
    }

    println("\nAll $passed MindTime SRS tests passed.")
}
