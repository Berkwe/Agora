package com.newoether.agora.mcp

import com.newoether.agora.data.McpTransportType
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class McpResourceWireTest {
    @Test
    fun `GET and resource RPCs share configured endpoint headers and negotiated session`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        val uri = "protonvpn://status"
        val failed = CompletableDeferred<Throwable>()
        server.executor = executor
        server.createContext("/mcp") { exchange ->
            try {
                assertEquals("/mcp", exchange.requestURI.toString())
                assertEquals("fixture", exchange.requestHeaders.getFirst("X-Test"))
                if (exchange.requestMethod == "GET") {
                    assertEquals("test-session", exchange.requestHeaders.getFirst("Mcp-Session-Id"))
                    assertEquals("2025-06-18", exchange.requestHeaders.getFirst("Mcp-Protocol-Version"))
                    assertEquals("text/event-stream", exchange.requestHeaders.getFirst("Accept"))
                    exchange.responseHeaders.set("Content-Type", "text/event-stream")
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.write(("event: message\ndata: {\"jsonrpc\":\"2.0\"," +
                        "\"method\":\"notifications/resources/updated\",\"params\":{\"uri\":\"$uri\"}}\n\n").toByteArray())
                } else {
                    val request = Json.parseToJsonElement(exchange.requestBody.bufferedReader().readText()) as JsonObject
                    val method = request.resourceString("method")
                    if (method != "initialize") {
                        assertEquals("test-session", exchange.requestHeaders.getFirst("Mcp-Session-Id"))
                        assertEquals("2025-06-18", exchange.requestHeaders.getFirst("Mcp-Protocol-Version"))
                    }
                    val payload = when (method) {
                        "initialize" -> {
                            exchange.responseHeaders.set("Mcp-Session-Id", "test-session")
                            """{"protocolVersion":"2025-06-18","capabilities":{"tools":{},"resources":{"subscribe":true}}}"""
                        }
                        "notifications/initialized" -> null
                        "tools/list" -> """{"tools":[]}"""
                        "resources/list" -> """{"resources":[{"uri":"$uri","name":"vpn_status"}]}"""
                        "resources/subscribe", "resources/read", "resources/unsubscribe" -> {
                            assertEquals(uri, (request["params"] as JsonObject).resourceString("uri"))
                            if (method == "resources/read") {
                                """{"contents":[{"uri":"$uri","text":"{\"state\":\"connected\"}"}]}"""
                            } else "{}"
                        }
                        else -> error("Unexpected $method")
                    }
                    if (payload == null) exchange.sendResponseHeaders(202, -1)
                    else {
                        val body = """{"jsonrpc":"2.0","id":${request["id"]},"result":$payload}""".toByteArray()
                        exchange.responseHeaders.set("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.write(body)
                    }
                }
            } catch (error: Throwable) {
                failed.complete(error)
            } finally {
                exchange.close()
            }
        }
        server.start()
        try {
            McpProtocolClient("http://127.0.0.1:${server.address.port}/mcp", mapOf("X-Test" to "fixture"),
                McpTransportType.STREAMABLE_HTTP).use { client ->
                withTimeout(8_000) {
                    assertEquals(emptyList<McpRemoteTool>(), client.listTools())
                    assertEquals(uri, client.resources.discover().single().uri)
                    val generation = client.resources.prepare()
                    client.resources.subscribe(generation, uri)
                    val updated = CompletableDeferred<String>()
                    val stream = launch {
                        try {
                            client.resources.stream(generation, {}) { updated.complete(it) }
                        } catch (_: java.io.EOFException) {
                            // Finite fake stream, unlike a live watch.
                        }
                    }
                    assertEquals(uri, updated.await())
                    stream.cancelAndJoin()
                    assertEquals(McpMappedStatus.CONNECTED,
                        client.resources.status(generation, uri, McpStatusMapping("state", "connected", "disabled")))
                    client.resources.unsubscribe(generation, uri)
                }
            }
        } catch (error: Throwable) {
            if (failed.isCompleted) throw failed.await()
            throw error
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }
}
