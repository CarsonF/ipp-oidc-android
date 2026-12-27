package family.full.ippoidc.service

import android.app.PendingIntent
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.print.PrintJobId
import android.print.PrinterId
import android.print.PrinterInfo
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import android.util.Log
import family.full.ippoidc.R
import family.full.ippoidc.appContainer
import family.full.ippoidc.ipp.CupsPrinterAttributes
import family.full.ippoidc.ipp.CupsPrinterSummary
import family.full.ippoidc.ipp.IppAuthException
import family.full.ippoidc.ipp.IppProtocol
import family.full.ippoidc.ipp.PrintJobOptions
import family.full.ippoidc.ui.MainActivity
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Android PrintService for remote CUPS/IPP queues secured with OIDC Bearer JWTs.
 * Works identically over Wi-Fi and cellular data without any Wi-Fi transport check.
 */
class IppPrintService : PrintService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val activeJobs = ConcurrentHashMap<PrintJobId, ActivePrintJob>()
    private val cachedCapabilities = ConcurrentHashMap<String, CupsPrinterAttributes>()

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession =
        IppPrinterDiscoverySession()

    override fun onPrintJobQueued(printJob: PrintJob) {
        val container = appContainer()
        val serverUrl = container.authManager.currentServerUrl()
        if (serverUrl.isNullOrBlank() || !container.authManager.isSignedIn()) {
            printJob.fail(getString(R.string.error_not_signed_in))
            return
        }

        val printJobId = printJob.id
        val info = printJob.info
        val rawLocalId = info.printerId?.localId
        if (rawLocalId.isNullOrBlank()) {
            printJob.fail(getString(R.string.error_missing_printer))
            return
        }
        val endpointPath = endpointPathFromLocalId(rawLocalId)
        val queueName = queueNameFromEndpointPath(endpointPath)

        val pfd = printJob.document.data
        if (pfd == null) {
            printJob.fail(getString(R.string.error_missing_document))
            return
        }

        if (printJob.isQueued) {
            printJob.start()
        }

        val jobHandle = ActivePrintJob(queueName = queueName, endpointPath = endpointPath)
        activeJobs[printJobId] = jobHandle

        jobHandle.coroutine = serviceScope.launch {
            var spoolFile: File? = null
            try {
                spoolFile = withContext(Dispatchers.IO) { spoolDocumentToTempFile(pfd) }
                val cachedAttrs = cachedCapabilities[endpointPath]
                val options = buildPrintJobOptions(
                    printJob = printJob,
                    username = container.authManager.currentUsername(),
                    supportedMedia = cachedAttrs?.mediaSupported.orEmpty(),
                )
                val submitted = container.ippClient.printJob(
                    serverUrl = serverUrl,
                    queueName = queueName,
                    options = options,
                    documentOpener = { FileInputStream(spoolFile) },
                    documentLength = spoolFile.length(),
                    canRetryDocument = true,
                    endpointPath = endpointPath,
                )
                jobHandle.cupsJobId = submitted.jobId
                Log.i(TAG, "Submitted Print-Job to $endpointPath -> job #${submitted.jobId}")

                trackJobToCompletion(
                    printJob = printJob,
                    serverUrl = serverUrl,
                    cupsJobId = submitted.jobId,
                    initialState = submitted.state,
                    endpointPath = endpointPath,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (authErr: IppAuthException) {
                Log.w(TAG, "Auth failed while printing to $endpointPath", authErr)
                if (!printJob.isCancelled && !printJob.isCompleted && !printJob.isFailed) {
                    printJob.fail(authErr.message ?: getString(R.string.error_auth_expired))
                }
            } catch (exc: Exception) {
                Log.e(TAG, "Failed to print job on $endpointPath", exc)
                if (!printJob.isCancelled && !printJob.isCompleted && !printJob.isFailed) {
                    printJob.fail(exc.message ?: getString(R.string.error_print_failed))
                }
            } finally {
                spoolFile?.delete()
                activeJobs.remove(printJobId, jobHandle)
            }
        }
    }

    override fun onRequestCancelPrintJob(printJob: PrintJob) {
        val printJobId = printJob.id
        val handle = activeJobs.remove(printJobId)
        handle?.coroutine?.cancel()

        val container = appContainer()
        val serverUrl = container.authManager.currentServerUrl()
        val cupsJobId = handle?.cupsJobId

        if (serverUrl != null && cupsJobId != null) {
            serviceScope.launch {
                runCatching {
                    container.ippClient.cancelJob(
                        serverUrl = serverUrl,
                        jobId = cupsJobId,
                        requestingUserName = container.authManager.currentUsername(),
                        endpointPath = handle.endpointPath,
                    )
                }.onFailure { exc ->
                    Log.w(TAG, "Cancel-Job failed for job #$cupsJobId", exc)
                }
                if (!printJob.isCancelled && !printJob.isCompleted && !printJob.isFailed) {
                    printJob.cancel()
                }
            }
        } else if (!printJob.isCancelled && !printJob.isCompleted && !printJob.isFailed) {
            printJob.cancel()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        activeJobs.clear()
    }

    //#region Job polling and document helpers
    private suspend fun trackJobToCompletion(
        printJob: PrintJob,
        serverUrl: String,
        cupsJobId: Int,
        initialState: Int,
        endpointPath: String,
    ) {
        val container = appContainer()
        var state = initialState
        var stateMessage: String? = null
        var attempt = 0

        while (true) {
            when (state) {
                IppProtocol.JOB_STATE_COMPLETED -> {
                    if (!printJob.isCompleted) printJob.complete()
                    return
                }

                IppProtocol.JOB_STATE_CANCELED -> {
                    if (!printJob.isCancelled) printJob.cancel()
                    return
                }

                IppProtocol.JOB_STATE_ABORTED -> {
                    if (!printJob.isFailed) {
                        printJob.fail(stateMessage ?: getString(R.string.error_job_aborted))
                    }
                    return
                }

                IppProtocol.JOB_STATE_PROCESSING_STOPPED -> {
                    if (!printJob.isBlocked) {
                        printJob.block(stateMessage ?: getString(R.string.status_printer_paused))
                    }
                }

                IppProtocol.JOB_STATE_PENDING,
                IppProtocol.JOB_STATE_PENDING_HELD,
                IppProtocol.JOB_STATE_PROCESSING,
                -> {
                    if (printJob.isBlocked) {
                        printJob.start()
                    }
                }
            }

            if (attempt >= MAX_POLL_ATTEMPTS) {
                // Stop polling cleanly after the maximum wait window without failing an active queue.
                Log.w(TAG, "Timed out polling CUPS job #$cupsJobId; last state=$state")
                printJob.complete()
                return
            }

            delay(pollIntervalMs(attempt))
            attempt++

            val status = container.ippClient.getJobAttributes(
                serverUrl = serverUrl,
                jobId = cupsJobId,
                endpointPath = endpointPath,
            )
            state = status.state
            stateMessage = status.stateMessage
                ?: status.stateReasons.firstOrNull { it != "none" }
        }
    }

    private fun pollIntervalMs(attempt: Int): Long = when {
        attempt < 4 -> 1_500L
        attempt < 10 -> 2_500L
        else -> 5_000L
    }

    private fun spoolDocumentToTempFile(pfd: ParcelFileDescriptor): File {
        val tempFile = File.createTempFile("ipp_job_", ".pdf", cacheDir)
        try {
            pfd.use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).use { input ->
                    FileOutputStream(tempFile).use { output ->
                        input.copyTo(output)
                    }
                }
            }
            return tempFile
        } catch (exc: Exception) {
            tempFile.delete()
            throw exc
        }
    }

    private fun buildPrintJobOptions(
        printJob: PrintJob,
        username: String?,
        supportedMedia: List<String>,
    ): PrintJobOptions {
        val info = printJob.info
        val attrs = info.attributes
        val mediaSize = attrs.mediaSize
        val pwgMedia = mediaSize?.let {
            CapabilitiesMapper.resolvePwgMediaName(
                androidMediaId = it.id,
                widthMils = it.widthMils,
                heightMils = it.heightMils,
                supportedPwgMedia = supportedMedia,
            )
        }
        val resolution = attrs.resolution?.let {
            CapabilitiesMapper.toIppResolution(it.horizontalDpi, it.verticalDpi)
        }
        return PrintJobOptions(
            jobName = info.label.takeIf { it.isNotBlank() } ?: "Android Print Job",
            requestingUserName = username,
            documentFormat = "application/pdf",
            copies = info.copies.coerceAtLeast(1),
            media = pwgMedia,
            sides = CapabilitiesMapper.toIppSides(attrs.duplexMode),
            colorMode = CapabilitiesMapper.toIppColorMode(attrs.colorMode),
            resolution = resolution,
        )
    }

    private fun mapPrinterStatus(state: Int, isAcceptingJobs: Boolean): Int {
        if (!isAcceptingJobs) return PrinterInfo.STATUS_UNAVAILABLE
        return when (state) {
            IppProtocol.PRINTER_STATE_IDLE -> PrinterInfo.STATUS_IDLE
            IppProtocol.PRINTER_STATE_PROCESSING -> PrinterInfo.STATUS_BUSY
            else -> PrinterInfo.STATUS_UNAVAILABLE
        }
    }
    private fun endpointPathFromLocalId(localId: String): String =
        if (localId.startsWith("/")) localId else "/printers/$localId"

    private fun queueNameFromEndpointPath(endpointPath: String): String {
        val clean = endpointPath.trim('/')
        return if (clean.startsWith("printers/")) {
            clean.removePrefix("printers/").ifEmpty { "ipp" }
        } else {
            clean.ifEmpty { "ipp" }
        }
    }
    //#endregion

    //#region Discovery session
    private inner class IppPrinterDiscoverySession : PrinterDiscoverySession() {
        private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val trackingJobs = ConcurrentHashMap<PrinterId, Job>()
        private var discoveryJob: Job? = null

        override fun onStartPrinterDiscovery(priorityList: List<PrinterId>) {
            refreshPrinters()
        }

        override fun onStopPrinterDiscovery() {
            discoveryJob?.cancel()
            discoveryJob = null
        }

        override fun onValidatePrinters(printerIds: List<PrinterId>) {
            refreshPrinters()
        }

        override fun onStartPrinterStateTracking(printerId: PrinterId) {
            trackingJobs.remove(printerId)?.cancel()
            val container = appContainer()
            val serverUrl = container.authManager.currentServerUrl() ?: return
            if (!container.authManager.isSignedIn()) return

            trackingJobs[printerId] = sessionScope.launch {
                val endpointPath = endpointPathFromLocalId(printerId.localId)
                val queueName = queueNameFromEndpointPath(endpointPath)
                try {
                    val attrs = container.ippClient.getPrinterAttributes(
                        serverUrl = serverUrl,
                        queueName = queueName,
                        endpointPath = endpointPath,
                    )
                    cachedCapabilities[endpointPath] = attrs
                    val mapped = CapabilitiesMapper.mapCapabilities(attrs)
                    val capabilities = CapabilitiesMapper.toAndroidCapabilities(printerId, mapped)
                    val builder = PrinterInfo.Builder(
                        printerId,
                        attrs.displayName,
                        mapPrinterStatus(attrs.state, attrs.isAcceptingJobs),
                    )
                        .setCapabilities(capabilities)
                        .setInfoIntent(buildInfoIntent(attrs.endpointPath))
                    buildDescription(attrs.location, attrs.makeAndModel)?.let {
                        builder.setDescription(it)
                    }
                    addPrinters(listOf(builder.build()))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (exc: Exception) {
                    Log.w(TAG, "Get-Printer-Attributes failed for $endpointPath", exc)
                }
            }
        }

        override fun onStopPrinterStateTracking(printerId: PrinterId) {
            trackingJobs.remove(printerId)?.cancel()
        }

        override fun onDestroy() {
            discoveryJob?.cancel()
            trackingJobs.values.forEach { it.cancel() }
            trackingJobs.clear()
            sessionScope.cancel()
        }

        private fun refreshPrinters() {
            discoveryJob?.cancel()
            val container = appContainer()
            val serverUrl = container.authManager.currentServerUrl()
            if (serverUrl.isNullOrBlank() || !container.authManager.isSignedIn()) {
                val existingIds = printers.map { it.id }
                if (existingIds.isNotEmpty()) removePrinters(existingIds)
                return
            }

            discoveryJob = sessionScope.launch {
                try {
                    val queues = container.ippClient.getPrinters(serverUrl)
                    val discovered = queues.map(::toPrinterInfo)
                    val discoveredIds = discovered.mapTo(HashSet()) { it.id }
                    val staleIds = printers.map { it.id }.filter { it !in discoveredIds }
                    if (staleIds.isNotEmpty()) {
                        removePrinters(staleIds)
                    }
                    if (discovered.isNotEmpty()) {
                        addPrinters(discovered)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (exc: Exception) {
                    Log.w(TAG, "CUPS-Get-Printers discovery failed", exc)
                }
            }
        }

        private fun toPrinterInfo(summary: CupsPrinterSummary): PrinterInfo {
            val id = generatePrinterId(summary.endpointPath)
            val existing = printers.firstOrNull { it.id == id }
            val builder = PrinterInfo.Builder(
                id,
                summary.displayName,
                mapPrinterStatus(summary.state, summary.isAcceptingJobs),
            )
                .setInfoIntent(buildInfoIntent(summary.endpointPath))
            buildDescription(summary.location, summary.makeAndModel)?.let {
                builder.setDescription(it)
            }
            existing?.capabilities?.let { builder.setCapabilities(it) }
            return builder.build()
        }

        private fun buildInfoIntent(endpointPath: String): PendingIntent {
            val intent = Intent(this@IppPrintService, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_QUEUE_NAME, endpointPath)
            }
            return PendingIntent.getActivity(
                this@IppPrintService,
                endpointPath.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun buildDescription(location: String?, makeAndModel: String?): String? =
            listOfNotNull(location, makeAndModel)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
                .takeIf { it.isNotBlank() }
    }
    //#endregion

    private class ActivePrintJob(
        val queueName: String,
        val endpointPath: String,
        @Volatile var cupsJobId: Int? = null,
        @Volatile var coroutine: Job? = null,
    )

    companion object {
        private const val TAG = "IppPrintService"
        private const val MAX_POLL_ATTEMPTS = 360
    }
}
