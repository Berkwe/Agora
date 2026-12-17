package com.newoether.agora.mcp

import com.newoether.agora.data.McpTransportType
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class McpResourceSubscriptionTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun protonVpnStatusSubscribeSuppressesBaselineFiltersDuplicatesNotifiesConnectDisconnectAndResubscribesOnSessionRefresh() =
        runBlocking {
            val vpnStatus = AtomicReference("""{"status":"disconnected"}""")
            val currentSession = AtomicReference("sess-1")
            val expireNextRead = AtomicBoolean(false)
            val subscribeCalls = AtomicInteger(0)
            val readCalls = AtomicInteger(0)

            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.executor = Executors.newCachedThreadPool()
            server.createContext("/mcp") { exchange ->
                try {
                    if (exchange.requestMethod.equals("GET", ignoreCase = true)) {
                        exchange.sendResponseHeaders(405, -1)
                        return@createContext
                    }
                    val body = exchange.requestBody.bufferedReader(StandardCharsets.UTF_8).readText()
                    val rpc = json.parseToJsonElement(body).jsonObject
                    val method = (rpc["method"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val id = rpc["id"]
                    val reqSession = exchange.requestHeaders.getFirst("Mcp-Session-Id")

                    fun sendJson(code: Int, payload: String, sessionId: String? = currentSession.get()) {
                        val bytes = payload.toByteArray(StandardCharsets.UTF_8)
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        if (sessionId != null) exchange.responseHeaders.add("Mcp-Session-Id", sessionId)
                        exchange.sendResponseHeaders(code, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                    }

                    when {
                        method == "initialize" -> sendJson(
                            200,
                            """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-11-25","capabilities":{"resources":{"subscribe":true}},"serverInfo":{"name":"proton-vpn-mcp","version":"1.0"}}}""",
                        )
                        method == "notifications/initialized" -> exchange.sendResponseHeaders(202, -1)
                        reqSession != null && reqSession != currentSession.get() -> exchange.sendResponseHeaders(404, -1)
                        method == "resources/subscribe" -> {
                            subscribeCalls.incrementAndGet()
                            sendJson(200, """{"jsonrpc":"2.0","id":$id,"result":{}}""")
                        }
                        method == "resources/read" -> {
                            if (expireNextRead.compareAndSet(true, false)) {
                                currentSession.set("sess-2")
                                exchange.sendResponseHeaders(404, -1)
                                return@createContext
                            }
                            readCalls.incrementAndGet()
                            val escaped = vpnStatus.get().replace("\"", "\\\"")
                            sendJson(
                                200,
                                """{"jsonrpc":"2.0","id":$id,"result":{"contents":[{"uri":"protonvpn://status","mimeType":"application/json","text":"$escaped"}]}}""",
                            )
                        }
                        else -> exchange.sendResponseHeaders(404, -1)
                    }
                } finally {
                    exchange.close()
                }
            }
            server.start()
            val endpoint = "http://127.0.0.1:${server.address.port}/mcp"

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val systemEvents = CopyOnWriteArrayList<McpResourceEvent>()
            val autoTurns = CopyOnWriteArrayList<McpResourceEvent>()
            val client = McpProtocolClient(
                endpoint = endpoint,
                customHeaders = emptyMap(),
                transportType = McpTransportType.STREAMABLE_HTTP,
            )
            val manager = McpResourceSubscriptionManager(
                scope = scope,
                workDispatcher = Dispatchers.Unconfined,
                onSystemNotify = { systemEvents += it },
                onAutoAgentTurn = { autoTurns += it },
            )

            try {
                manager.attachServer("proton", "Proton VPN", client)
                manager.subscribe(
                    McpResourceSubscriptionConfig(
                        serverId = "proton",
                        uri = "protonvpn://status",
                        enabled = true,
                        inAppNotification = true,
                        systemNotification = true,
                        autoAgentTurn = false,
                    ),
                )

                // 1. Initial subscribe + baseline read must NOT emit an event.
                assertEquals(1, subscribeCalls.get())
                assertEquals(1, readCalls.get())
                assertNull(manager.latestBanner.value)
                assertTrue(systemEvents.isEmpty())
                assertTrue(autoTurns.isEmpty())

                // 2. Duplicate notification with unchanged payload must be filtered out.
                val dupEvent = manager.handleResourceUpdated("proton", "protonvpn://status")
                assertNull(dupEvent)
                assertTrue(systemEvents.isEmpty())

                // 3. Connect transition emits in-app + Android notification, but NOT auto agent turn.
                vpnStatus.set("""{"status":"connected","server":"NL#42"}""")
                val connectEvent = manager.handleResourceUpdated("proton", "protonvpn://status")
                assertNotNull(connectEvent)
                assertTrue(connectEvent!!.contentText.contains("connected"))
                assertEquals("""{"status":"disconnected"}""", connectEvent.previousText)
                assertFalse(connectEvent.autoAgentTurn)
                assertEquals(1, systemEvents.size)
                assertEquals(connectEvent, manager.latestBanner.value)
                assertTrue(autoTurns.isEmpty())

                // 4. Session expiry triggers re-initialize + automatic resubscribe + disconnect event.
                expireNextRead.set(true)
                vpnStatus.set("""{"status":"disconnected"}""")
                val disconnectEvent = manager.handleResourceUpdated("proton", "protonvpn://status")
                assertNotNull(disconnectEvent)
                assertTrue(disconnectEvent!!.contentText.contains("disconnected"))
                assertEquals(2, systemEvents.size)
                val deadline = System.currentTimeMillis() + 2_000L
                while (subscribeCalls.get() < 2 && System.currentTimeMillis() < deadline) {
                    kotlinx.coroutines.delay(20)
                }
                assertTrue(
                    "Expected automatic resubscribe after session refresh, got ${subscribeCalls.get()}",
                    subscribeCalls.get() >= 2,
                )
            } finally {
                client.close()
                scope.cancel()
                server.stop(0)
            }
        }
}
