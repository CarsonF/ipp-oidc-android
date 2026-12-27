package family.full.passprint.ipp

import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class IppClientTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun attachesBearerHeaderToAllIppPathsIncludingJobsAndCancel() = runTest {
        val tokenProvider = object : AuthTokenProvider {
            override suspend fun getValidAccessToken(forceRefresh: Boolean): String = "jwt-token-123"
        }
        val client = IppClient(OkHttpClient(), tokenProvider)
        val baseUrl = server.url("").toString().trimEnd('/')

        // 1. CUPS-Get-Printers on /
        enqueueIppResponse(
            IppMessage(
                code = IppProtocol.STATUS_SUCCESSFUL_OK,
                requestId = 1,
                groups = listOf(
                    IppAttributeGroup(
                        tag = IppProtocol.TAG_PRINTER_ATTRIBUTES,
                        attributes = listOf(
                            IppAttribute("printer-name", listOf(IppValue.TextVal("Canon_MX490", IppProtocol.TAG_NAME_WITHOUT_LANGUAGE))),
                            IppAttribute("printer-info", listOf(IppValue.TextVal("Canon MX490", IppProtocol.TAG_TEXT_WITHOUT_LANGUAGE))),
                        ),
                    ),
                ),
            ),
        )
        // 2. Print-Job on /printers/Canon_MX490
        enqueueIppResponse(jobStatusResponse(jobId = 42, state = IppProtocol.JOB_STATE_PROCESSING))
        // 3. Get-Job-Attributes on /jobs/42
        enqueueIppResponse(jobStatusResponse(jobId = 42, state = IppProtocol.JOB_STATE_COMPLETED))
        // 4. Cancel-Job on /jobs/42
        enqueueIppResponse(IppMessage(code = IppProtocol.STATUS_SUCCESSFUL_OK, requestId = 4, groups = emptyList()))

        val printers = client.getPrinters(baseUrl)
        assertEquals(1, printers.size)

        val pdfPayload = "%PDF-1.7\ntest-page\n%%EOF".toByteArray()
        val submitted = client.printJob(
            serverUrl = baseUrl,
            queueName = "Canon_MX490",
            options = PrintJobOptions(jobName = "Doc", requestingUserName = "alice"),
            documentOpener = { ByteArrayInputStream(pdfPayload) },
            documentLength = pdfPayload.size.toLong(),
            canRetryDocument = true,
        )
        assertEquals(42, submitted.jobId)

        val polled = client.getJobAttributes(baseUrl, 42)
        assertEquals(IppProtocol.JOB_STATE_COMPLETED, polled.state)
        assertTrue(polled.isTerminal)

        client.cancelJob(baseUrl, 42, "alice")

        val req1 = server.takeRequest()
        assertEquals("/", req1.path)
        assertEquals("Bearer jwt-token-123", req1.getHeader("Authorization"))
        assertEquals("application/ipp", req1.getHeader("Content-Type"))

        val req2 = server.takeRequest()
        assertEquals("/printers/Canon_MX490", req2.path)
        assertEquals("Bearer jwt-token-123", req2.getHeader("Authorization"))
        val decodedPrint = IppCodec.decode(req2.body.readByteArray())
        assertEquals(IppProtocol.OP_PRINT_JOB, decodedPrint.code)
        assertArrayEquals(pdfPayload, decodedPrint.documentData)

        val req3 = server.takeRequest()
        assertEquals("/jobs/42", req3.path)
        assertEquals("Bearer jwt-token-123", req3.getHeader("Authorization"))
        assertEquals(IppProtocol.OP_GET_JOB_ATTRIBUTES, IppCodec.decode(req3.body.readByteArray()).code)

        val req4 = server.takeRequest()
        assertEquals("/jobs/42", req4.path)
        assertEquals("Bearer jwt-token-123", req4.getHeader("Authorization"))
        assertEquals(IppProtocol.OP_CANCEL_JOB, IppCodec.decode(req4.body.readByteArray()).code)
    }

    @Test
    fun retriesOnceWithForcedRefreshOnUnauthorized() = runTest {
        val refreshCount = AtomicInteger(0)
        val tokenProvider = object : AuthTokenProvider {
            override suspend fun getValidAccessToken(forceRefresh: Boolean): String {
                return if (forceRefresh) {
                    refreshCount.incrementAndGet()
                    "fresh-jwt"
                } else {
                    "stale-jwt"
                }
            }
        }
        val client = IppClient(OkHttpClient(), tokenProvider)
        val baseUrl = server.url("").toString().trimEnd('/')

        server.enqueue(MockResponse().setResponseCode(401))
        enqueueIppResponse(jobStatusResponse(jobId = 7, state = IppProtocol.JOB_STATE_COMPLETED))

        val status = client.getJobAttributes(baseUrl, 7)

        assertEquals(7, status.jobId)
        assertEquals(1, refreshCount.get())
        assertEquals("Bearer stale-jwt", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer fresh-jwt", server.takeRequest().getHeader("Authorization"))
    }

    //#region Helpers
    private fun enqueueIppResponse(message: IppMessage) {
        val bytes = IppCodec.encode(message)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", IppProtocol.CONTENT_TYPE)
                .setBody(Buffer().write(bytes)),
        )
    }

    private fun jobStatusResponse(jobId: Int, state: Int): IppMessage = IppMessage(
        code = IppProtocol.STATUS_SUCCESSFUL_OK,
        requestId = 1,
        groups = listOf(
            IppAttributeGroup(
                tag = IppProtocol.TAG_JOB_ATTRIBUTES,
                attributes = listOf(
                    IppAttribute("job-id", listOf(IppValue.IntVal(jobId))),
                    IppAttribute("job-uri", listOf(IppValue.TextVal("ipp://localhost/jobs/$jobId", IppProtocol.TAG_URI))),
                    IppAttribute("job-state", listOf(IppValue.IntVal(state, IppProtocol.TAG_ENUM))),
                ),
            ),
        ),
    )
    //#endregion
}
