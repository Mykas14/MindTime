package org.mindtime.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import org.mindtime.app.core.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** Zero-dependency local HTTP/HTTPS sync server backed by PolicyService. */
class MindTimeServer(
    private val port: Int = 8080,
    private val stateFile: File? = null,
    private val tlsKeystore: File? = null,
    private val tlsPassword: String? = null,
    val service: PolicyService = PolicyService()
) {
    private var server: HttpServer? = null
    private var executor: ExecutorService? = null
    private val persistLock = Any()
    private class PayloadTooLargeException : RuntimeException("Request body exceeds 1 MB limit")
    val actualPort: Int get() = server?.address?.port ?: port

    fun start() {
        stateFile?.takeIf { it.exists() }?.let { file ->
            runCatching { service.restoreState(file.readText(StandardCharsets.UTF_8)) }
        }
        val srv = if (tlsKeystore != null && tlsPassword != null) {
            val ks = KeyStore.getInstance("JKS").apply {
                FileInputStream(tlsKeystore).use { load(it, tlsPassword.toCharArray()) }
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(ks, tlsPassword.toCharArray())
            }
            val ssl = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
            HttpsServer.create(InetSocketAddress(port), 64).apply {
                httpsConfigurator = HttpsConfigurator(ssl)
            }
        } else {
            HttpServer.create(InetSocketAddress(port), 64)
        }
        val pool = Executors.newCachedThreadPool()
        srv.executor = pool
        srv.createContext("/api/") { ex -> handle(ex) }
        srv.start()
        executor = pool
        server = srv
    }

    fun stop() {
        persist()
        server?.stop(0)
        server = null
        executor?.shutdownNow()
        executor = null
    }

    private fun persist() {
        val target = stateFile ?: return
        synchronized(persistLock) {
            val parent = target.absoluteFile.parentFile
            parent?.mkdirs()
            val tmp = File(parent, "${target.name}.tmp")
            tmp.writeText(service.serializeState(), StandardCharsets.UTF_8)
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    private fun readLimitedBody(ex: HttpExchange, maxBytes: Int = 1_048_576): String {
        val buf = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0
        ex.requestBody.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) throw PayloadTooLargeException()
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray().toString(StandardCharsets.UTF_8)
    }

    private fun handle(ex: HttpExchange) {
        try {
            val method = ex.requestMethod.uppercase()
            val path = ex.requestURI.path
            val query = parseQuery(ex.requestURI.rawQuery)
            val bodyStr = readLimitedBody(ex)
            val body = if (bodyStr.isBlank()) emptyMap() else MiniJson.parseObject(bodyStr)

            when {
                method == "GET" && path == "/api/health" ->
                    respond(ex, 200, linkedMapOf("ok" to true, "time" to System.currentTimeMillis()))

                method == "POST" && path == "/api/auth/register" -> {
                    val res = service.register(
                        body.reqStr("displayName"),
                        body.reqStr("email"),
                        body.reqStr("password"),
                        Role.valueOf(body.reqStr("role").uppercase())
                    )
                    persist()
                    respond(ex, 200, authMap(res))
                }

                method == "POST" && path == "/api/auth/login" -> {
                    val res = service.login(body.reqStr("email"), body.reqStr("password"))
                    persist()
                    respond(ex, 200, authMap(res))
                }

                method == "POST" && path == "/api/pairing/create" -> {
                    val user = requireUser(ex)
                    val code = service.createPairingCode(user.userId)
                    persist()
                    respond(ex, 200, pairingMap(code))
                }

                method == "GET" && path == "/api/pairing/preview" -> {
                    requireUser(ex)
                    val code = service.previewPairingCode(query["code"] ?: throw IllegalArgumentException("Missing code"))
                    respond(ex, 200, pairingMap(code))
                }

                method == "POST" && path == "/api/pairing/confirm" -> {
                    val user = requireUser(ex)
                    val link = service.confirmPairing(
                        body.reqStr("code"), user.userId,
                        body.reqStr("deviceId"), body.str("deviceName") ?: "Student Device"
                    )
                    persist()
                    respond(ex, 200, linkMap(link))
                }

                method == "GET" && path == "/api/links" -> {
                    val user = requireUser(ex)
                    val list = when (user.role) {
                        Role.PARENT -> service.getLinksForParent(user.userId).map(::linkMap)
                        Role.STUDENT -> listOfNotNull(service.getActiveLinkForStudent(user.userId, query["deviceId"])?.let(::linkMap))
                    }
                    respond(ex, 200, linkedMapOf("links" to list))
                }

                method == "POST" && path == "/api/links/unlink" -> {
                    val user = requireUser(ex)
                    val link = service.unlinkDevice(user.userId, body.reqStr("linkId"))
                    persist()
                    respond(ex, 200, linkMap(link))
                }

                method == "POST" && path == "/api/usage/upload" -> {
                    val user = requireUser(ex)
                    val deviceId = body.reqStr("deviceId")
                    val perApp = linkedMapOf<String, List<Span>>()
                    body["perAppSpans"].asObj().forEach { (appId, arr) ->
                        perApp[appId] = arr.asArr().map { pair ->
                            val p = pair.asArr()
                            Span((p[0] as Number).toLong(), (p[1] as Number).toLong())
                        }
                    }
                    val allSpans = body["allActivitySpans"].asArr().map { pair ->
                        val p = pair.asArr()
                        Span((p[0] as Number).toLong(), (p[1] as Number).toLong())
                    }
                    val apps = body["installedApps"].asArr().map {
                        val m = it.asObj()
                        InstalledAppInfo(m.reqStr("appId"), m.str("appName") ?: m.reqStr("appId"))
                    }
                    val syncTime = service.uploadUsage(user.userId, deviceId, perApp, allSpans, apps)
                    persist()
                    respond(ex, 200, linkedMapOf("lastSyncTime" to syncTime))
                }

                method == "GET" && path == "/api/apps" -> {
                    val user = requireUser(ex)
                    val deviceId = query["deviceId"] ?: throw IllegalArgumentException("Missing deviceId")
                    val apps = service.getEligibleApps(user.userId, deviceId)
                    respond(ex, 200, linkedMapOf("apps" to apps.map { linkedMapOf("appId" to it.appId, "appName" to it.appName) }))
                }

                method == "GET" && path == "/api/reports/daily" -> {
                    val user = requireUser(ex)
                    val deviceId = query["deviceId"] ?: throw IllegalArgumentException("Missing deviceId")
                    val date = query["date"]?.let(LocalDate::parse) ?: LocalDate.now()
                    val zone = query["zone"]?.let(ZoneId::of) ?: ZoneId.systemDefault()
                    val rep = service.getDailyReport(user.userId, deviceId, date, zone)
                    respond(ex, 200, linkedMapOf(
                        "date" to rep.date.toString(),
                        "perAppMs" to rep.perAppMs,
                        "totalMs" to rep.totalMs,
                        "lastSyncTime" to rep.lastSyncTime
                    ))
                }

                method == "GET" && path == "/api/reports/weekly" -> {
                    val user = requireUser(ex)
                    val deviceId = query["deviceId"] ?: throw IllegalArgumentException("Missing deviceId")
                    val endDate = query["date"]?.let(LocalDate::parse) ?: LocalDate.now()
                    val zone = query["zone"]?.let(ZoneId::of) ?: ZoneId.systemDefault()
                    val rep = service.getWeeklyReport(user.userId, deviceId, endDate, zone)
                    respond(ex, 200, linkedMapOf(
                        "endDate" to rep.endDate.toString(),
                        "dailyTotalsMs" to rep.dailyTotalsMs.mapKeys { it.key.toString() },
                        "totalMs" to rep.totalMs,
                        "lastSyncTime" to rep.lastSyncTime,
                        "sleepEstimate" to linkedMapOf(
                            "date" to rep.sleepEstimate.date.toString(),
                            "startTime" to rep.sleepEstimate.startTime,
                            "endTime" to rep.sleepEstimate.endTime,
                            "durationMs" to rep.sleepEstimate.durationMs,
                            "available" to rep.sleepEstimate.available,
                            "label" to rep.sleepEstimate.label
                        )
                    ))
                }

                method == "POST" && path == "/api/rules" -> {
                    val user = requireUser(ex)
                    val rule = service.setRule(
                        user.userId,
                        body.reqStr("linkId"),
                        body.reqStr("appId"),
                        body.str("appName") ?: body.reqStr("appId"),
                        RuleState.valueOf(body.reqStr("state").uppercase())
                    )
                    persist()
                    respond(ex, 200, rule.toMap())
                }

                method == "GET" && path == "/api/rules" -> {
                    val user = requireUser(ex)
                    val linkId = query["linkId"] ?: throw IllegalArgumentException("Missing linkId")
                    val rules = service.getRulesForParent(user.userId, linkId)
                    respond(ex, 200, linkedMapOf("rules" to rules.map { it.toMap() }))
                }

                method == "GET" && path == "/api/device/sync" -> {
                    val user = requireUser(ex)
                    val deviceId = query["deviceId"] ?: throw IllegalArgumentException("Missing deviceId")
                    val payload = service.pollDeviceSync(user.userId, deviceId)
                    persist()
                    respond(ex, 200, linkedMapOf(
                        "activeLink" to payload.activeLink?.let(::linkMap),
                        "revokedLinkIds" to payload.revokedLinkIds,
                        "rules" to payload.rules.map { it.toMap() },
                        "serverTime" to payload.serverTime
                    ))
                }

                method == "POST" && path == "/api/rules/ack" -> {
                    val user = requireUser(ex)
                    val receipt = AckReceipt.fromMap(body)
                    val accepted = service.acknowledgeRule(user.userId, receipt)
                    persist()
                    respond(ex, 200, linkedMapOf("accepted" to accepted))
                }

                else -> respond(ex, 404, linkedMapOf("error" to "Not found: $path"))
            }
        } catch (e: PayloadTooLargeException) {
            respond(ex, 413, linkedMapOf("error" to (e.message ?: "Payload too large")))
        } catch (e: SecurityException) {
            respond(ex, 403, linkedMapOf("error" to (e.message ?: "Forbidden")))
        } catch (e: IllegalArgumentException) {
            respond(ex, 400, linkedMapOf("error" to (e.message ?: "Bad request")))
        } catch (e: IllegalStateException) {
            respond(ex, 409, linkedMapOf("error" to (e.message ?: "Conflict")))
        } catch (e: Exception) {
            respond(ex, 500, linkedMapOf("error" to (e.message ?: "Server error")))
        }
    }

    private fun requireUser(ex: HttpExchange): User {
        val header = ex.requestHeaders.getFirst("Authorization") ?: ""
        val token = if (header.startsWith("Bearer ", ignoreCase = true)) header.substring(7).trim() else null
        return service.authenticateToken(token)
    }

    private fun authMap(res: AuthResult) = linkedMapOf(
        "token" to res.token,
        "user" to linkedMapOf(
            "userId" to res.user.userId,
            "displayName" to res.user.displayName,
            "email" to res.user.email,
            "role" to res.user.role.name
        )
    )

    private fun pairingMap(code: PairingCode) = linkedMapOf(
        "code" to code.code,
        "parentId" to code.parentId,
        "parentName" to code.parentName,
        "createdAt" to code.createdAt,
        "expiresAt" to code.expiresAt,
        "used" to code.used
    )

    private fun linkMap(link: FamilyLink) = linkedMapOf(
        "linkId" to link.linkId,
        "parentId" to link.parentId,
        "parentName" to link.parentName,
        "deviceId" to link.deviceId,
        "deviceName" to link.deviceName,
        "studentId" to link.studentId,
        "active" to link.active,
        "linkedAt" to link.linkedAt,
        "revokedAt" to link.revokedAt
    )

    private fun respond(ex: HttpExchange, status: Int, data: Map<String, Any?>) {
        val bytes = MiniJson.stringify(data).toByteArray(StandardCharsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun parseQuery(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return raw.split('&').mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null
            else URLDecoder.decode(part.substring(0, idx), "UTF-8") to URLDecoder.decode(part.substring(idx + 1), "UTF-8")
        }.toMap()
    }
}

fun main(args: Array<String>) {
    var port = 8080
    var statePath = "build/server/server-state.json"
    var ksPath: String? = null
    var ksPass: String? = null
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--port" -> port = args.getOrNull(++i)?.toIntOrNull() ?: port
            "--state" -> statePath = args.getOrNull(++i) ?: statePath
            "--tls-keystore" -> ksPath = args.getOrNull(++i)
            "--tls-password" -> ksPass = args.getOrNull(++i)
        }
        i++
    }
    val srv = MindTimeServer(
        port = port,
        stateFile = File(statePath),
        tlsKeystore = ksPath?.let(::File),
        tlsPassword = ksPass
    )
    srv.start()
    val scheme = if (ksPath != null) "https" else "http"
    println("MindTimeSyncServer listening on $scheme://0.0.0.0:${srv.actualPort} (state: $statePath)")
    Thread.currentThread().join()
}
