package app.hushcast.automute.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class DesktopWorkerClientQuotaTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val jobPollCount = AtomicInteger(0)
    private val refreshCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        DesktopWorkerClient.cloudTokenRefresher = null
        refreshCalls.set(0)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/jobs") { ex ->
            if (ex.requestURI.path == "/v1/jobs") {
                val payload = """{"error":"QUOTA_EXCEEDED","remainingSeconds":120}""".toByteArray()
                ex.sendResponseHeaders(402, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            } else {
                jobPollCount.incrementAndGet()
                val payload = """{"error":"QUOTA_EXCEEDED","remainingSeconds":0}""".toByteArray()
                ex.sendResponseHeaders(402, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
        }
        server.createContext("/auth/v1/jobs") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization")
            if (auth != "Bearer fresh-jwt") {
                val payload = """{"error":"UNAUTHORIZED"}""".toByteArray()
                ex.sendResponseHeaders(401, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
                return@createContext
            }
            val payload = """{"jobId":"job-ok","episodeId":"ep1","state":"READY","progressPercent":100,"stageLabel":"Done","rev":1}""".toByteArray()
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        DesktopWorkerClient.cloudTokenRefresher = null
        server.stop(0)
    }

    @Test
    fun `submitJob throws QuotaExceededException as non-retryable DesktopWorkerJobException on HTTP 402`() = runBlocking {
        val caught = runCatching {
            DesktopWorkerClient.submitJob(
                baseUrl = baseUrl,
                token = "jwt",
                request = DesktopJobRequest(episodeId = "ep1", audioUrl = "https://example.com/a.mp3")
            )
        }.exceptionOrNull()

        assertTrue("Expected QuotaExceededException, got $caught", caught is DesktopWorkerClient.QuotaExceededException)
        assertTrue("Expected DesktopWorkerJobException, got $caught", caught is DesktopWorkerClient.DesktopWorkerJobException)
        val jobEx = caught as DesktopWorkerClient.DesktopWorkerJobException
        assertFalse(jobEx.retryable)
        assertEquals("QUOTA_EXCEEDED", jobEx.errorCode)
        assertEquals(120, (caught as DesktopWorkerClient.QuotaExceededException).remainingSeconds)
    }

    @Test
    fun `pollJobUntilReady does not retry HTTP 402`() = runBlocking {
        val caught = runCatching {
            DesktopWorkerClient.pollJobUntilReady(
                baseUrl = baseUrl,
                token = "jwt",
                jobId = "job-402",
                pollIntervalMs = 10L
            )
        }.exceptionOrNull()

        assertTrue("Expected QuotaExceededException, got $caught", caught is DesktopWorkerClient.QuotaExceededException)
        assertEquals(0, (caught as DesktopWorkerClient.QuotaExceededException).remainingSeconds)
        assertEquals(1, jobPollCount.get())
    }

    @Test
    fun `401 on submitJob and getJob refreshes cloud JWT once and retries`() = runBlocking {
        DesktopWorkerClient.cloudTokenRefresher = {
            refreshCalls.incrementAndGet()
            "fresh-jwt"
        }

        val submitted = DesktopWorkerClient.submitJob(
            baseUrl = "$baseUrl/auth",
            token = "expired-jwt",
            request = DesktopJobRequest(episodeId = "ep1", audioUrl = "https://example.com/a.mp3")
        )
        assertEquals("job-ok", submitted.jobId)
        assertEquals(1, refreshCalls.get())

        val fetched = DesktopWorkerClient.getJob(
            baseUrl = "$baseUrl/auth",
            token = "expired-jwt",
            jobId = "job-ok"
        )
        assertEquals("READY", fetched.state)
        assertEquals(2, refreshCalls.get())
    }
}
