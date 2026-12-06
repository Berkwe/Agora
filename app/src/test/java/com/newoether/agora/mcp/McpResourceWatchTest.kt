package com.newoether.agora.mcp

import java.io.EOFException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class McpResourceWatchTest {
    private val uri = "protonvpn://status"
    private val mapping = McpStatusMapping("state", "connected", "disabled")

    @Test
    fun `exact notification URI and top-level JSON status`() {
        assertNull(resourceUpdateUri(envelope("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"notifications/resources/updated\",\"params\":{\"uri\":\"$uri\"}}")))
        assertEquals(uri, resourceUpdateUri(envelope("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/resources/updated\",\"params\":{\"uri\":\"$uri\"}}")))
        assertEquals(McpMappedStatus.CONNECTED, mapping.read(contents(uri, "connected"), uri))
        assertEquals(McpMappedStatus.DISCONNECTED, mapping.read(contents(uri, "disabled"), uri))
        assertNull(mapping.read(contents(uri, "reconnecting"), uri))
        assertNull(mapping.read(contents("mock://other", "connected"), uri))
    }

    @Test
    fun `mapped watch ignores flaps and only confirms stable disconnect after update`() = runTest {
        val fake = FakeMcp()
        val events = mutableListOf<McpResourceEvent>()
        val job = backgroundScope.launch {
            watchMcpResources(fake.protocol, setOf(uri), mapping, { true }, {}, { events += it })
        }
        runCurrent()
        assertEquals(1, fake.reads)
        fake.update("disabled", uri = "mock://other")
        advanceTimeBy(10_000)
        assertEquals(1, fake.reads)
        fake.update("disabled")
        advanceTimeBy(1_000)
        fake.update("connected")
        advanceTimeBy(5_000)
        assertEquals(emptyList<McpResourceEvent>(), events)
        fake.update("disabled")
        advanceTimeBy(1_000)
        fake.update("disabled")
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(listOf(McpResourceEvent.DISCONNECTED), events)
        val unchangedReads = fake.reads
        advanceTimeBy(10_000)
        assertEquals(unchangedReads, fake.reads)
        fake.update("connected")
        advanceTimeBy(1_000)
        assertEquals(listOf(McpResourceEvent.DISCONNECTED, McpResourceEvent.CONNECTED), events)
        job.cancelAndJoin()
        assertEquals(1, fake.unsubscribes)
    }

    @Test
    fun `generic watch deduplicates and reconnects silently with fresh baseline`() = runTest {
        val fake = FakeMcp()
        val events = mutableListOf<McpResourceEvent>()
        val phases = mutableListOf<McpWatchPhase>()
        val job = backgroundScope.launch {
            watchMcpResources(fake.protocol, setOf(uri), isCurrent = { true },
                onPhase = { phases += it }, onChanged = { events += it })
        }
        runCurrent()
        fake.update("connected")
        advanceTimeBy(1_000)
        assertEquals(emptyList<McpResourceEvent>(), events)
        fake.update("reconnecting")
        fake.update("disabled")
        advanceTimeBy(1_000)
        assertEquals(listOf(McpResourceEvent.CHANGED), events)
        fake.state = "connected"
        fake.signal.send(null)
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(listOf(McpResourceEvent.CHANGED), events)
        assertEquals(2, fake.subscribes)
        assertEquals(McpWatchPhase.LIVE, phases.last())
        job.cancelAndJoin()
    }

    private inner class FakeMcp {
        var state = "connected"
        var reads = 0
        var subscribes = 0
        var unsubscribes = 0
        val signal = Channel<String?>(Channel.UNLIMITED)
        val protocol = McpResourceProtocol(
            prepare = { 42L },
            request = { generation, method, params ->
                assertEquals(42L, generation)
                assertEquals(uri, params.resourceString("uri"))
                when (method) {
                    "resources/subscribe" -> { subscribes++; buildJsonObject {} }
                    "resources/unsubscribe" -> { unsubscribes++; buildJsonObject {} }
                    "resources/read" -> { reads++; contents(uri, state) }
                    else -> error("Unexpected $method")
                }
            },
            stream = { generation, open, updated ->
                assertEquals(42L, generation)
                open()
                while (true) updated(signal.receive() ?: throw EOFException())
            },
        )

        fun update(value: String, uri: String = this@McpResourceWatchTest.uri) {
            state = value
            check(signal.trySend(uri).isSuccess)
        }
    }

    private fun contents(uri: String, state: String) = buildJsonObject {
        put("contents", buildJsonArray {
            add(buildJsonObject {
                put("uri", uri)
                put("mimeType", "application/json")
                put("text", buildJsonObject { put("state", state) }.toString())
            })
        })
    }

    private fun envelope(input: String) = Json.parseToJsonElement(input) as JsonObject
}
