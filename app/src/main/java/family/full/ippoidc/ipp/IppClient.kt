package family.full.ippoidc.ipp

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source

/** Authenticated IPP-over-HTTPS client supporting CUPS and standard RFC 8011 IPP servers. */
class IppClient(
    private val httpClient: OkHttpClient,
    private val tokenProvider: AuthTokenProvider,
) {
    private val nextRequestId = AtomicInteger(1)

    suspend fun getPrinters(serverUrl: String): List<CupsPrinterSummary> {
        val enteredPath = extractNormalizedPath(serverUrl)
        if (enteredPath.isNotEmpty()) {
            val defaultName = defaultQueueNameForPath(enteredPath)
            val attrs = getPrinterAttributes(
                serverUrl = serverUrl,
                queueName = defaultName,
                endpointPath = enteredPath,
            )
            return listOf(attrs.toSummary())
        }

        val request = IppOperations.buildCupsGetPrinters(nextId())
        val response = try {
            executeIpp(
                url = buildEndpointUrl(serverUrl, "/"),
                bodyFactory = { IppCodec.encode(request).toRequestBody(IPP_MEDIA_TYPE) },
                retryOnUnauthorized = true,
            )
        } catch (httpErr: IppHttpException) {
            if (httpErr.httpCode == 404 || httpErr.httpCode == 405) {
                return probeStandaloneIpp(serverUrl, allowEmptyOnNotFound = false)
            }
            throw httpErr
        }

        if (response.code in CUPS_FALLBACK_STATUS_CODES) {
            val allowEmpty = response.code == IppProtocol.STATUS_CLIENT_ERROR_NOT_FOUND
            return probeStandaloneIpp(serverUrl, allowEmptyOnNotFound = allowEmpty)
        }

        return IppOperations.parseCupsGetPrinters(response)
    }

    suspend fun getPrinterAttributes(
        serverUrl: String,
        queueName: String,
        endpointPath: String = "/printers/$queueName",
    ): CupsPrinterAttributes {
        val cleanPath = normalizeEndpointPath(endpointPath)
        val request = IppOperations.buildGetPrinterAttributes(
            requestId = nextId(),
            printerUri = IppOperations.localEndpointUri(cleanPath),
        )
        val response = executeIpp(
            url = buildEndpointUrl(serverUrl, cleanPath),
            bodyFactory = { IppCodec.encode(request).toRequestBody(IPP_MEDIA_TYPE) },
            retryOnUnauthorized = true,
        )
        return IppOperations.parsePrinterAttributes(
            queueName = queueName,
            response = response,
            endpointPath = cleanPath,
        )
    }

    suspend fun printJob(
        serverUrl: String,
        queueName: String,
        options: PrintJobOptions,
        documentOpener: () -> InputStream,
        documentLength: Long = -1L,
        canRetryDocument: Boolean = false,
        endpointPath: String = "/printers/$queueName",
    ): CupsJobStatus {
        val cleanPath = normalizeEndpointPath(endpointPath)
        val headerBytes = IppCodec.encode(
            IppOperations.buildPrintJobHeader(
                requestId = nextId(),
                printerUri = IppOperations.localEndpointUri(cleanPath),
                options = options,
            ),
        )
        val response = executeIpp(
            url = buildEndpointUrl(serverUrl, cleanPath),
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

    suspend fun getJobAttributes(
        serverUrl: String,
        jobId: Int,
        endpointPath: String? = null,
    ): CupsJobStatus {
        val useCupsJobEndpoint = endpointPath == null ||
            normalizeEndpointPath(endpointPath).startsWith("/printers/")
        val targetPath: String
        val request: IppMessage
        if (useCupsJobEndpoint) {
            targetPath = "/jobs/$jobId"
            request = IppOperations.buildGetJobAttributes(
                requestId = nextId(),
                jobUri = IppOperations.localJobUri(jobId),
            )
        } else {
            targetPath = normalizeEndpointPath(endpointPath)
            request = IppOperations.buildGetJobAttributesByPrinter(
                requestId = nextId(),
                printerUri = IppOperations.localEndpointUri(targetPath),
                jobId = jobId,
            )
        }
        val response = executeIpp(
            url = buildEndpointUrl(serverUrl, targetPath),
            bodyFactory = { IppCodec.encode(request).toRequestBody(IPP_MEDIA_TYPE) },
            retryOnUnauthorized = true,
        )
        return IppOperations.parseJobStatus(response, "Get-Job-Attributes")
    }

    suspend fun cancelJob(
        serverUrl: String,
        jobId: Int,
        requestingUserName: String?,
        endpointPath: String? = null,
    ) {
        val useCupsJobEndpoint = endpointPath == null ||
            normalizeEndpointPath(endpointPath).startsWith("/printers/")
        val targetPath: String
        val request: IppMessage
        if (useCupsJobEndpoint) {
            targetPath = "/jobs/$jobId"
            request = IppOperations.buildCancelJob(
                requestId = nextId(),
                jobUri = IppOperations.localJobUri(jobId),
                requestingUserName = requestingUserName,
            )
        } else {
            targetPath = normalizeEndpointPath(endpointPath)
            request = IppOperations.buildCancelJobByPrinter(
                requestId = nextId(),
                printerUri = IppOperations.localEndpointUri(targetPath),
                jobId = jobId,
                requestingUserName = requestingUserName,
            )
        }
        val response = executeIpp(
            url = buildEndpointUrl(serverUrl, targetPath),
            bodyFactory = { IppCodec.encode(request).toRequestBody(IPP_MEDIA_TYPE) },
            retryOnUnauthorized = true,
        )
        IppOperations.parseCancelJob(response)
    }

    //#region Request execution and fallback helpers
    private suspend fun probeStandaloneIpp(
        serverUrl: String,
        allowEmptyOnNotFound: Boolean,
    ): List<CupsPrinterSummary> = try {
        val attrs = getPrinterAttributes(
            serverUrl = serverUrl,
            queueName = DEFAULT_STANDALONE_NAME,
            endpointPath = DEFAULT_IPP_PATH,
        )
        listOf(attrs.toSummary())
    } catch (httpErr: IppHttpException) {
        if (allowEmptyOnNotFound && httpErr.httpCode == 404) {
            emptyList()
        } else {
            throw httpErr
        }
    } catch (ippErr: IppProtocolException) {
        if (allowEmptyOnNotFound && ippErr.statusCode == IppProtocol.STATUS_CLIENT_ERROR_NOT_FOUND) {
            emptyList()
        } else {
            throw ippErr
        }
    }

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
                    throw IppHttpException(
                        httpCode = response.code,
                        message = "IPP HTTP error ${response.code}: ${response.message}",
                    )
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
        val parsed = serverUrl.trimEnd('/').toHttpUrl()
        val builder = HttpUrl.Builder()
            .scheme(parsed.scheme)
            .host(parsed.host)
            .port(parsed.port)
        val cleanSegments = path.trim('/').split('/').filter { it.isNotEmpty() }
        for (segment in cleanSegments) {
            builder.addPathSegment(segment)
        }
        return builder.build().toString()
    }

    private fun extractNormalizedPath(serverUrl: String): String {
        val parsed = serverUrl.trimEnd('/').toHttpUrl()
        val clean = parsed.encodedPath.trimEnd('/')
        return if (clean.isEmpty() || clean == "/") "" else clean
    }

    private fun normalizeEndpointPath(path: String): String {
        val trimmed = path.trim()
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        return "/" + trimmed.trim('/')
    }

    private fun defaultQueueNameForPath(endpointPath: String): String {
        val clean = normalizeEndpointPath(endpointPath)
        if (clean.startsWith("/printers/")) {
            return clean.removePrefix("/printers/").trim('/').ifEmpty { DEFAULT_STANDALONE_NAME }
        }
        return DEFAULT_STANDALONE_NAME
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
        const val DEFAULT_IPP_PATH: String = "/ipp/print"
        const val DEFAULT_STANDALONE_NAME: String = "ipp"

        private val IPP_MEDIA_TYPE = IppProtocol.CONTENT_TYPE.toMediaType()
        private val CUPS_FALLBACK_STATUS_CODES = setOf(
            IppProtocol.STATUS_SERVER_ERROR_OPERATION_NOT_SUPPORTED,
            IppProtocol.STATUS_CLIENT_ERROR_NOT_FOUND,
            IppProtocol.STATUS_CLIENT_ERROR_BAD_REQUEST,
        )
    }
    //#endregion
}

interface AuthTokenProvider {
    suspend fun getValidAccessToken(forceRefresh: Boolean = false): String
}

class IppAuthException(message: String, cause: Throwable? = null) : IOException(message, cause)

class IppHttpException(
    val httpCode: Int,
    message: String,
) : IOException(message)
