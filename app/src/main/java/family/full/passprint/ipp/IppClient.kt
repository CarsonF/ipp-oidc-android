package family.full.passprint.ipp

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source

/** Authenticated IPP-over-HTTPS client using standard Android TLS verification. */
class IppClient(
    private val httpClient: OkHttpClient,
    private val tokenProvider: AuthTokenProvider,
) {
    private val nextRequestId = AtomicInteger(1)

    suspend fun getPrinters(serverUrl: String): List<CupsPrinterSummary> {
        val request = IppOperations.buildCupsGetPrinters(nextId())
        val response = executeIpp(
            url = buildEndpointUrl(serverUrl, "/"),
            bodyFactory = { IppCodec.encode(request).toRequestBody(IPP_MEDIA_TYPE) },
            retryOnUnauthorized = true,
        )
        return IppOperations.parseCupsGetPrinters(response)
    }

    suspend fun getPrinterAttributes(
        serverUrl: String,
        queueName: String,
    ): CupsPrinterAttributes {
        val request = IppOperations.buildGetPrinterAttributes(
            requestId = nextId(),
            printerUri = IppOperations.localPrinterUri(queueName),
        )
        val response = executeIpp(
            url = buildEndpointUrl(serverUrl, "/printers/$queueName"),
            bodyFactory = { IppCodec.encode(request).toRequestBody(IPP_MEDIA_TYPE) },
            retryOnUnauthorized = true,
        )
        return IppOperations.parsePrinterAttributes(queueName, response)
    }

    suspend fun printJob(
        serverUrl: String,
        queueName: String,
        options: PrintJobOptions,
        documentOpener: () -> InputStream,
        documentLength: Long = -1L,
        canRetryDocument: Boolean = false,
    ): CupsJobStatus {
        val headerBytes = IppCodec.encode(
            IppOperations.buildPrintJobHeader(
                requestId = nextId(),
                printerUri = IppOperations.localPrinterUri(queueName),
                options = options,
            ),
        )
        val response = executeIpp(
            url = buildEndpointUrl(serverUrl, "/printers/$queueName"),
            bodyFactory = {
                StreamingIppRequestBody(
                    headerBytes = headerBytes,
                    documentOpener = documentOpener,
                    documentLength = documentLength,
                )
            },
            retryOnUnauthorized = canRetryDocument,
        )
        return IppOperations.parseJobStatus(response, "Print-Job")
    }

    suspend fun getJobAttributes(serverUrl: String, jobId: Int): CupsJobStatus {
        val request = IppOperations.buildGetJobAttributes(
            requestId = nextId(),
            jobUri = IppOperations.localJobUri(jobId),
        )
        val response = executeIpp(
            url = buildEndpointUrl(serverUrl, "/jobs/$jobId"),
            bodyFactory = { IppCodec.encode(request).toRequestBody(IPP_MEDIA_TYPE) },
            retryOnUnauthorized = true,
        )
        return IppOperations.parseJobStatus(response, "Get-Job-Attributes")
    }

    suspend fun cancelJob(
        serverUrl: String,
        jobId: Int,
        requestingUserName: String?,
    ) {
        val request = IppOperations.buildCancelJob(
            requestId = nextId(),
            jobUri = IppOperations.localJobUri(jobId),
            requestingUserName = requestingUserName,
        )
        val response = executeIpp(
            url = buildEndpointUrl(serverUrl, "/jobs/$jobId"),
            bodyFactory = { IppCodec.encode(request).toRequestBody(IPP_MEDIA_TYPE) },
            retryOnUnauthorized = true,
        )
        IppOperations.parseCancelJob(response)
    }

    //#region Request execution
    private suspend fun executeIpp(
        url: String,
        bodyFactory: () -> RequestBody,
        retryOnUnauthorized: Boolean,
    ): IppMessage = withContext(Dispatchers.IO) {
        var token = tokenProvider.getValidAccessToken(forceRefresh = false)
        var attempt = 0
        while (true) {
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", IppProtocol.CONTENT_TYPE)
                .post(bodyFactory())
                .build()

            val decoded = httpClient.newCall(request).execute().use { response ->
                if (response.code == 401 && retryOnUnauthorized && attempt == 0) {
                    null
                } else if (response.code == 401) {
                    throw IppAuthException("Server rejected Bearer token (HTTP 401)")
                } else if (response.code == 403) {
                    throw IppAuthException("Account is not authorized to print (HTTP 403)")
                } else if (!response.isSuccessful) {
                    throw IOException("IPP HTTP error ${response.code}: ${response.message}")
                } else {
                    val body = response.body ?: throw IOException("Empty IPP HTTP response body")
                    IppCodec.decode(body.byteStream())
                }
            }
            if (decoded != null) {
                return@withContext decoded
            }
            attempt++
            token = tokenProvider.getValidAccessToken(forceRefresh = true)
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable")
    }

    private fun buildEndpointUrl(serverUrl: String, path: String): String {
        val base = serverUrl.trimEnd('/').toHttpUrl()
        val builder = base.newBuilder()
        val cleanSegments = path.trim('/').split('/').filter { it.isNotEmpty() }
        for (segment in cleanSegments) {
            builder.addPathSegment(segment)
        }
        return builder.build().toString()
    }

    private fun nextId(): Int = nextRequestId.getAndUpdate { if (it >= Int.MAX_VALUE) 1 else it + 1 }

    private class StreamingIppRequestBody(
        private val headerBytes: ByteArray,
        private val documentOpener: () -> InputStream,
        private val documentLength: Long,
    ) : RequestBody() {
        override fun contentType() = IPP_MEDIA_TYPE

        override fun contentLength(): Long =
            if (documentLength >= 0L) headerBytes.size.toLong() + documentLength else -1L

        override fun writeTo(sink: BufferedSink) {
            sink.write(headerBytes)
            documentOpener().use { stream ->
                sink.writeAll(stream.source())
            }
        }
    }

    companion object {
        private val IPP_MEDIA_TYPE = IppProtocol.CONTENT_TYPE.toMediaType()
    }
    //#endregion
}

interface AuthTokenProvider {
    suspend fun getValidAccessToken(forceRefresh: Boolean = false): String
}

class IppAuthException(message: String, cause: Throwable? = null) : IOException(message, cause)
