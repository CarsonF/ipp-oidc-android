package family.full.ippoidc.ipp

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

    @Test
    fun fallsBackToStandaloneIppOnOperationNotSupportedAndUsesPrinterUriForJobs() = runTest {
        val tokenProvider = object : AuthTokenProvider {
            override suspend fun getValidAccessToken(forceRefresh: Boolean): String = "jwt-standalone"
        }
        val client = IppClient(OkHttpClient(), tokenProvider)
        val baseUrl = server.url("").toString().trimEnd('/')

        // 1. CUPS-Get-Printers on / -> 0x0501 server-error-operation-not-supported
        enqueueIppResponse(
            IppMessage(
                code = IppProtocol.STATUS_SERVER_ERROR_OPERATION_NOT_SUPPORTED,
                requestId = 1,
                groups = emptyList(),
            ),
        )
        // 2. Fallback Get-Printer-Attributes on /ipp/print
        enqueueIppResponse(standalonePrinterAttributesResponse(info = "Office Laser"))
        // 3. Print-Job on /ipp/print
        enqueueIppResponse(jobStatusResponse(jobId = 17, state = IppProtocol.JOB_STATE_PROCESSING))
        // 4. Get-Job-Attributes on /ipp/print (printer-uri + job-id)
        enqueueIppResponse(jobStatusResponse(jobId = 17, state = IppProtocol.JOB_STATE_COMPLETED))
        // 5. Cancel-Job on /ipp/print (printer-uri + job-id)
        enqueueIppResponse(IppMessage(code = IppProtocol.STATUS_SUCCESSFUL_OK, requestId = 5, groups = emptyList()))

        val printers = client.getPrinters(baseUrl)
        assertEquals(1, printers.size)
        val printer = printers.single()
        assertEquals("/ipp/print", printer.endpointPath)
        assertEquals("Office Laser", printer.displayName)
        assertEquals(false, printer.isCupsQueue)

        val pdfPayload = "%PDF-1.7\nstandalone\n%%EOF".toByteArray()
        val submitted = client.printJob(
            serverUrl = baseUrl,
            queueName = printer.queueName,
            options = PrintJobOptions(jobName = "Report", requestingUserName = "alice"),
            documentOpener = { ByteArrayInputStream(pdfPayload) },
            documentLength = pdfPayload.size.toLong(),
            canRetryDocument = true,
            endpointPath = printer.endpointPath,
        )
        assertEquals(17, submitted.jobId)

        val polled = client.getJobAttributes(baseUrl, 17, endpointPath = printer.endpointPath)
        assertEquals(IppProtocol.JOB_STATE_COMPLETED, polled.state)

        client.cancelJob(baseUrl, 17, "alice", endpointPath = printer.endpointPath)

        // Verify wire requests
        val req1 = server.takeRequest()
        assertEquals("/", req1.path)
        assertEquals(IppProtocol.OP_CUPS_GET_PRINTERS, IppCodec.decode(req1.body.readByteArray()).code)

        val req2 = server.takeRequest()
        assertEquals("/ipp/print", req2.path)
        assertEquals("Bearer jwt-standalone", req2.getHeader("Authorization"))
        val decodedAttrReq = IppCodec.decode(req2.body.readByteArray())
        assertEquals(IppProtocol.OP_GET_PRINTER_ATTRIBUTES, decodedAttrReq.code)
        assertEquals(
            "ipp://localhost/ipp/print",
            decodedAttrReq.group(IppProtocol.TAG_OPERATION_ATTRIBUTES)!!.firstString("printer-uri"),
        )

        val req3 = server.takeRequest()
        assertEquals("/ipp/print", req3.path)
        val decodedPrint = IppCodec.decode(req3.body.readByteArray())
        assertEquals(IppProtocol.OP_PRINT_JOB, decodedPrint.code)
        assertEquals(
            "ipp://localhost/ipp/print",
            decodedPrint.group(IppProtocol.TAG_OPERATION_ATTRIBUTES)!!.firstString("printer-uri"),
        )
        assertArrayEquals(pdfPayload, decodedPrint.documentData)

        val req4 = server.takeRequest()
        assertEquals("/ipp/print", req4.path)
        assertEquals("Bearer jwt-standalone", req4.getHeader("Authorization"))
        val decodedJobAttr = IppCodec.decode(req4.body.readByteArray())
        assertEquals(IppProtocol.OP_GET_JOB_ATTRIBUTES, decodedJobAttr.code)
        val jobAttrOps = decodedJobAttr.group(IppProtocol.TAG_OPERATION_ATTRIBUTES)!!
        assertEquals("ipp://localhost/ipp/print", jobAttrOps.firstString("printer-uri"))
        assertEquals(17, jobAttrOps.firstInt("job-id"))

        val req5 = server.takeRequest()
        assertEquals("/ipp/print", req5.path)
        assertEquals("Bearer jwt-standalone", req5.getHeader("Authorization"))
        val decodedCancel = IppCodec.decode(req5.body.readByteArray())
        assertEquals(IppProtocol.OP_CANCEL_JOB, decodedCancel.code)
        val cancelOps = decodedCancel.group(IppProtocol.TAG_OPERATION_ATTRIBUTES)!!
        assertEquals("ipp://localhost/ipp/print", cancelOps.firstString("printer-uri"))
        assertEquals(17, cancelOps.firstInt("job-id"))
    }

    @Test
    fun fallsBackToStandaloneIppOnHttp404AndProbesEnteredNonRootPathDirectly() = runTest {
        val tokenProvider = object : AuthTokenProvider {
            override suspend fun getValidAccessToken(forceRefresh: Boolean): String = "jwt-404"
        }
        val client = IppClient(OkHttpClient(), tokenProvider)
        val baseUrl = server.url("").toString().trimEnd('/')

        // Case A: HTTP 404 on / -> fallback to /ipp/print
        server.enqueue(MockResponse().setResponseCode(404))
        enqueueIppResponse(standalonePrinterAttributesResponse(info = "Standalone 404"))

        val fromFallback = client.getPrinters(baseUrl)
        assertEquals(1, fromFallback.size)
        assertEquals("/ipp/print", fromFallback.single().endpointPath)
        assertEquals("/", server.takeRequest().path)
        assertEquals("/ipp/print", server.takeRequest().path)

        // Case B: User enters explicit non-root path -> probes that path directly
        enqueueIppResponse(standalonePrinterAttributesResponse(info = "Custom Path Printer"))
        val fromCustomPath = client.getPrinters("$baseUrl/custom/ipp")
        assertEquals(1, fromCustomPath.size)
        assertEquals("/custom/ipp", fromCustomPath.single().endpointPath)
        assertEquals("Custom Path Printer", fromCustomPath.single().displayName)
        assertEquals("/custom/ipp", server.takeRequest().path)
    }

    //#region Helpers
    private fun standalonePrinterAttributesResponse(info: String): IppMessage = IppMessage(
        code = IppProtocol.STATUS_SUCCESSFUL_OK,
        requestId = 1,
        groups = listOf(
            IppAttributeGroup(
                tag = IppProtocol.TAG_PRINTER_ATTRIBUTES,
                attributes = listOf(
                    IppAttribute("printer-info", listOf(IppValue.TextVal(info, IppProtocol.TAG_TEXT_WITHOUT_LANGUAGE))),
                    IppAttribute("printer-state", listOf(IppValue.IntVal(IppProtocol.PRINTER_STATE_IDLE, IppProtocol.TAG_ENUM))),
                    IppAttribute("printer-is-accepting-jobs", listOf(IppValue.BoolVal(true))),
                ),
            ),
        ),
    )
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
