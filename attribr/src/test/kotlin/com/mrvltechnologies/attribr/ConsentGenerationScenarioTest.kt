// SPDX-License-Identifier: MIT
//
// Audit A06 scenario coverage (plain JVM, controlled transport, no Robolectric, NOT device QA):
//   suspend -> withdraw -> regrant -> resume of the queue drain; in-flight failure after withdrawal; successive
//   sends across a withdrawal against a real localhost server; persisted queue across a "restart"; erasure after
//   withdrawal. Synthetic payloads only.
//
// Run with: ./gradlew :attribr:testDebugUnitTest

package com.mrvltechnologies.attribr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ConsentGenerationScenarioTest {

    private class Consent {
        val granted = AtomicBoolean(false)
        val generation = AtomicLong(0)
        /** Mirrors ConsentManager: a non-GRANTED transition bumps the generation; GRANTED does not. */
        fun grant() { granted.set(true) }
        fun withdraw() { generation.incrementAndGet(); granted.set(false) }
    }

    private fun event(id: String, erasure: Boolean = false) = QueuedEvent(
        id = id,
        kind = if (erasure) EventKind.EVENT else EventKind.TRACK,
        endpoint = if (erasure) "attribr-delete-user-data" else "attribr-track",
        method = if (erasure) "DELETE" else "POST",
        payload = """{"k":"$id"}""",
        enqueuedAt = 1_700_000_000_000L,
        attempts = 0,
    )

    private fun newQueue(file: File, consent: Consent) =
        EventQueue(DeviceStateStore(file), null, 500, RecordingLogger()) { consent.granted.get() }

    /** The same ordering Attribr.setConsent applies: state first, then purge of tracking payloads. */
    private fun withdraw(consent: Consent, queue: EventQueue) { consent.withdraw(); queue.clear() }

    private fun drain(queue: EventQueue, consent: Consent, send: (QueuedEvent) -> NetworkResult) =
        QueueDrain.run(queue, RecordingLogger(), { consent.granted.get() }, { consent.generation.get() }, send)

    private fun ok() = NetworkResult.Success(200, "{}")

    // ── suspend -> withdraw -> regrant -> resume ─────────────────────────

    @Test fun suspendedDrain_withdrawThenRegrant_doesNotSendStaleSnapshot() {
        val consent = Consent().apply { grant() }
        val queue = newQueue(tempStateFile("gen_a"), consent)
        listOf("a", "b", "c", "d").forEach { queue.enqueue(event(it)) }

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sent = java.util.Collections.synchronizedList(mutableListOf<String>())
        val ex = Executors.newSingleThreadExecutor()
        try {
            val f = ex.submit {
                drain(queue, consent) { e ->
                    sent.add(e.id)
                    if (e.id == "a") { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
                    ok()
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            withdraw(consent, queue)   // purge storage while the drain is suspended in request #1
            consent.grant()            // regrant BEFORE the drain resumes
            release.countDown()
            f.get(5, TimeUnit.SECONDS)
        } finally { release.countDown(); ex.shutdownNow() }

        assertEquals("only the request already on the wire may exist", listOf("a"), sent.toList())
        assertEquals(0, queue.peek().size)
    }

    @Test fun suspendedDrain_itemQueuedUnderNewGrantIsNotSentByStaleDrain_butByNextDrain() {
        val consent = Consent().apply { grant() }
        val queue = newQueue(tempStateFile("gen_b"), consent)
        queue.enqueue(event("old1")); queue.enqueue(event("old2"))
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val sent = java.util.Collections.synchronizedList(mutableListOf<String>())
        val ex = Executors.newSingleThreadExecutor()
        try {
            val f = ex.submit {
                drain(queue, consent) { e ->
                    sent.add(e.id)
                    if (e.id == "old1") { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
                    ok()
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            withdraw(consent, queue); consent.grant()
            queue.enqueue(event("new1"))                       // legitimately queued under the new grant
            release.countDown(); f.get(5, TimeUnit.SECONDS)
        } finally { release.countDown(); ex.shutdownNow() }
        assertEquals(listOf("old1"), sent.toList())
        assertEquals("new-grant item stays queued for the next drain", listOf("new1"), queue.peek().map { it.id })
        // The regrant's own flush (Attribr.setConsent -> executeTracking { flushQueue() }) is serialised behind the
        // stale drain on the single-thread executor, so it runs next and delivers it.
        drain(queue, consent) { e -> sent.add(e.id); ok() }
        assertEquals(listOf("old1", "new1"), sent.toList())
        assertEquals(0, queue.peek().size)
    }

    // ── in-flight failure after withdrawal ───────────────────────────────

    @Test fun inFlightFailureAfterWithdrawal_isNotRequeuedOrCountedAndNotRetried() {
        val consent = Consent().apply { grant() }
        val queue = newQueue(tempStateFile("gen_c"), consent)
        queue.enqueue(event("a")); queue.enqueue(event("b"))
        val sends = AtomicInteger()
        drain(queue, consent) { e ->
            sends.incrementAndGet()
            withdraw(consent, queue)                           // withdrawal lands while request #1 is in flight
            consent.grant()                                    // ...and the user re-consents before it fails
            NetworkResult.Failure(500, null)                   // a plain failure that did NOT see the generation change
        }
        assertEquals(1, sends.get())
        assertEquals("failed in-flight item must not be requeued/revived", 0, queue.peek().size)
    }

    @Test fun lateTrackingEnqueueAfterWithdrawalIsRejectedByQueue() {
        val consent = Consent().apply { grant() }
        val queue = newQueue(tempStateFile("gen_d"), consent)
        withdraw(consent, queue)
        queue.enqueue(event("late"))
        assertEquals(0, queue.peek().size)
    }

    // ── erasure after withdrawal ─────────────────────────────────────────

    @Test fun erasureQueuedBeforeWithdrawalIsStillDelivered_evenBehindStaleItems() {
        val consent = Consent().apply { grant() }
        val queue = newQueue(tempStateFile("gen_e"), consent)
        queue.enqueue(event("t1")); queue.enqueue(event("del", erasure = true)); queue.enqueue(event("t2"))
        withdraw(consent, queue)
        assertEquals("purge keeps explicit erasure only", listOf("del"), queue.peek().map { it.id })
        val sent = mutableListOf<String>()
        drain(queue, consent) { e -> sent.add(e.id); ok() }   // consent is revoked while draining
        assertEquals(listOf("del"), sent)
        assertEquals(0, queue.peek().size)
    }

    @Test fun staleItemsBeforeErasureInSnapshotAreSkippedButErasureStillDelivered() {
        val consent = Consent().apply { grant() }
        val queue = newQueue(tempStateFile("gen_f"), consent)
        queue.enqueue(event("t1")); queue.enqueue(event("t2")); queue.enqueue(event("del", erasure = true))
        val sent = mutableListOf<String>()
        drain(queue, consent) { e ->
            sent.add(e.id)
            if (e.id == "t1") consent.withdraw()               // withdrawal during request #1 (storage NOT purged here)
            ok()
        }
        assertEquals("t2 skipped (stale), erasure delivered", listOf("t1", "del"), sent)
    }

    // ── process restart with persisted state ─────────────────────────────

    @Test fun restartAfterWithdrawal_persistedQueueHoldsOnlyErasure_andNothingIsRevived() {
        val file = tempStateFile("gen_g")
        val consent = Consent().apply { grant() }
        val q1 = newQueue(file, consent)
        q1.enqueue(event("t1")); q1.enqueue(event("del", erasure = true)); q1.enqueue(event("t2"))
        withdraw(consent, q1)                                    // persisted purge
        // "restart": fresh consent (generation resets to 0, not granted) + fresh queue over the same file
        val consent2 = Consent()
        val q2 = newQueue(file, consent2)
        q2.clear()                                               // Attribr.initialize: if (!isGranted) eventQueue.clear()
        assertEquals(listOf("del"), q2.peek().map { it.id })
        consent2.grant()                                         // post-restart regrant
        val sent = mutableListOf<String>()
        drain(q2, consent2) { e -> sent.add(e.id); ok() }
        assertEquals("no old tracking payload is revived by a post-restart regrant", listOf("del"), sent)
    }

    // ── successive sends with withdrawal between them (real localhost HTTP) ──

    @Test fun successiveSendsAcrossWithdrawal_overRealSocket() {
        val server = CountingServer()
        server.use {
            val consent = Consent().apply { grant() }
            val client = NetworkClient("test-public-key", AttribrConfiguration(baseURL = server.url), RecordingLogger(),
                { consent.generation.get() }) { consent.granted.get() }
            assertTrue("A while granted", client.post("attribr-track", """{"k":"a"}""") is NetworkResult.Success)
            assertEquals(1, server.requests.get())
            consent.withdraw()
            val b = client.post("attribr-track", """{"k":"b"}""")
            assertTrue("B after withdrawal", b is NetworkResult.Failure && b.error is ConsentUnavailableException)
            assertEquals("B never reached the socket", 1, server.requests.get())
            val del = client.delete("attribr-delete-user-data", "{}")
            assertTrue("erasure after withdrawal", del is NetworkResult.Success)
            assertEquals(2, server.requests.get())
            consent.grant()
            assertTrue("C under the new grant", client.post("attribr-track", """{"k":"c"}""") is NetworkResult.Success)
            assertEquals(3, server.requests.get())
        }
    }

    @Test fun inFlightHttp500AfterWithdrawalAndRegrant_isMarkedConsentUnavailable_notRetryable() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val server = CountingServer(status = 500) { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
        server.use {
            val consent = Consent().apply { grant() }
            val client = NetworkClient("test-public-key", AttribrConfiguration(baseURL = server.url), RecordingLogger(),
                { consent.generation.get() }) { consent.granted.get() }
            val ex = Executors.newSingleThreadExecutor()
            try {
                val f = ex.submit<NetworkResult> { client.post("attribr-track", "{}") }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                consent.withdraw(); consent.grant()
                release.countDown()
                val r = f.get(5, TimeUnit.SECONDS)
                assertTrue(r is NetworkResult.Failure && r.error is ConsentUnavailableException)
            } finally { release.countDown(); ex.shutdownNow() }
        }
    }

    private class CountingServer(private val status: Int = 200, private val onRequest: () -> Unit = {}) : java.io.Closeable {
        private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val worker = Executors.newCachedThreadPool()
        val requests = AtomicInteger()
        val url = "http://127.0.0.1:${listener.localPort}"
        init {
            worker.submit {
                try {
                    while (!listener.isClosed) {
                        val socket = listener.accept()
                        worker.submit {
                            socket.use { s ->
                                s.soTimeout = 5000
                                val input = s.getInputStream().bufferedReader()
                                var length = 0
                                while (true) {
                                    val line = input.readLine() ?: break
                                    if (line.isEmpty()) break
                                    if (line.startsWith("Content-Length:", true)) length = line.substringAfter(':').trim().toInt()
                                }
                                repeat(length) { input.read() }
                                requests.incrementAndGet()
                                onRequest()
                                s.getOutputStream().write("HTTP/1.1 $status R\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray())
                            }
                        }
                    }
                } catch (_: Throwable) {}
            }
        }
        override fun close() { listener.close(); worker.shutdownNow() }
    }
}
