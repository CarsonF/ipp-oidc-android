package family.full.ippoidc.ipp

import java.net.URI

/** Builders and parsers for the five CUPS/IPP operations used by the PrintService. */
object IppOperations {
    fun buildCupsGetPrinters(requestId: Int): IppMessage = IppMessage(
        code = IppProtocol.OP_CUPS_GET_PRINTERS,
        requestId = requestId,
        groups = listOf(
            IppAttributeGroup(
                tag = IppProtocol.TAG_OPERATION_ATTRIBUTES,
                attributes = listOf(
                    charsetAttr(),
                    languageAttr(),
                    keywordAttr(
                        "requested-attributes",
                        listOf(
                            "printer-name",
                            "printer-uri-supported",
                            "printer-info",
                            "printer-location",
                            "printer-make-and-model",
                            "printer-state",
                            "printer-state-reasons",
                            "printer-is-accepting-jobs",
                            "marker-names",
                            "marker-levels",
                            "marker-low-levels",
                            "marker-high-levels",
                            "marker-colors",
                            "marker-types",
                        ),
                    ),
                ),
            ),
        ),
    )

    fun parseCupsGetPrinters(response: IppMessage): List<CupsPrinterSummary> {
        if (response.code == IppProtocol.STATUS_CLIENT_ERROR_NOT_FOUND) {
            return emptyList()
        }
        requireSuccess(response, "CUPS-Get-Printers")
        return response.groupsWithTag(IppProtocol.TAG_PRINTER_ATTRIBUTES).mapNotNull { group ->
            val uri = group.firstString("printer-uri-supported")
            val queueName = group.firstString("printer-name")
                ?: uri?.let(::extractQueueNameFromUri)
                ?: return@mapNotNull null
            val stateReasons = group.strings("printer-state-reasons")
            CupsPrinterSummary(
                queueName = queueName,
                displayName = group.firstString("printer-info")?.takeIf { it.isNotBlank() }
                    ?: queueName,
                location = group.firstString("printer-location")?.takeIf { it.isNotBlank() },
                makeAndModel = group.firstString("printer-make-and-model")?.takeIf { it.isNotBlank() },
                state = group.firstInt("printer-state") ?: IppProtocol.PRINTER_STATE_IDLE,
                stateReasons = stateReasons,
                isAcceptingJobs = group.firstBoolean("printer-is-accepting-jobs") ?: true,
                markers = parsePrinterMarkers(group),
                alerts = parsePrinterAlerts(stateReasons),
            )
        }
    }

    fun buildGetPrinterAttributes(requestId: Int, printerUri: String): IppMessage = IppMessage(
        code = IppProtocol.OP_GET_PRINTER_ATTRIBUTES,
        requestId = requestId,
        groups = listOf(
            IppAttributeGroup(
                tag = IppProtocol.TAG_OPERATION_ATTRIBUTES,
                attributes = listOf(
                    charsetAttr(),
                    languageAttr(),
                    uriAttr("printer-uri", printerUri),
                    keywordAttr(
                        "requested-attributes",
                        listOf(
                            "printer-name",
                            "printer-info",
                            "printer-location",
                            "printer-make-and-model",
                            "printer-state",
                            "printer-state-reasons",
                            "printer-is-accepting-jobs",
                            "media-supported",
                            "media-default",
                            "print-color-mode-supported",
                            "print-color-mode-default",
                            "color-supported",
                            "sides-supported",
                            "sides-default",
                            "printer-resolution-supported",
                            "printer-resolution-default",
                            "document-format-supported",
                            "copies-supported",
                            "media-top-margin-supported",
                            "media-bottom-margin-supported",
                            "media-left-margin-supported",
                            "media-right-margin-supported",
                            "marker-names",
                            "marker-levels",
                            "marker-low-levels",
                            "marker-high-levels",
                            "marker-colors",
                            "marker-types",
                        ),
                    ),
                ),
            ),
        ),
    )

    fun parsePrinterAttributes(
        queueName: String,
        response: IppMessage,
        endpointPath: String = "/printers/$queueName",
    ): CupsPrinterAttributes {
        requireSuccess(response, "Get-Printer-Attributes")
        val group = response.group(IppProtocol.TAG_PRINTER_ATTRIBUTES)
            ?: throw IppProtocolException(response.code, "Missing printer attributes group")
        val stateReasons = group.strings("printer-state-reasons")
        val resolvedName = group.firstString("printer-name")?.takeIf { it.isNotBlank() }
            ?: group.firstString("printer-info")?.takeIf { it.isNotBlank() }
            ?: queueName
        return CupsPrinterAttributes(
            queueName = resolvedName,
            displayName = group.firstString("printer-info")?.takeIf { it.isNotBlank() }
                ?: resolvedName,
            location = group.firstString("printer-location")?.takeIf { it.isNotBlank() },
            makeAndModel = group.firstString("printer-make-and-model")?.takeIf { it.isNotBlank() },
            state = group.firstInt("printer-state") ?: IppProtocol.PRINTER_STATE_IDLE,
            stateReasons = stateReasons,
            isAcceptingJobs = group.firstBoolean("printer-is-accepting-jobs") ?: true,
            mediaSupported = group.strings("media-supported"),
            mediaDefault = group.firstString("media-default"),
            colorModesSupported = group.strings("print-color-mode-supported"),
            colorModeDefault = group.firstString("print-color-mode-default"),
            colorSupported = group.firstBoolean("color-supported") ?: false,
            sidesSupported = group.strings("sides-supported"),
            sidesDefault = group.firstString("sides-default"),
            resolutionsSupported = group.resolutions("printer-resolution-supported"),
            resolutionDefault = group.firstResolution("printer-resolution-default"),
            documentFormatsSupported = group.strings("document-format-supported"),
            copiesRange = group.firstRange("copies-supported"),
            topMarginsHundredthsMm = group.ints("media-top-margin-supported"),
            bottomMarginsHundredthsMm = group.ints("media-bottom-margin-supported"),
            leftMarginsHundredthsMm = group.ints("media-left-margin-supported"),
            rightMarginsHundredthsMm = group.ints("media-right-margin-supported"),
            markers = parsePrinterMarkers(group),
            alerts = parsePrinterAlerts(stateReasons),
            endpointPath = endpointPath,
        )
    }

    fun buildPrintJobHeader(
        requestId: Int,
        printerUri: String,
        options: PrintJobOptions,
    ): IppMessage {
        val opAttrs = mutableListOf(
            charsetAttr(),
            languageAttr(),
            uriAttr("printer-uri", printerUri),
        )
        options.requestingUserName?.takeIf { it.isNotBlank() }?.let {
            opAttrs.add(nameAttr("requesting-user-name", it))
        }
        options.jobName?.takeIf { it.isNotBlank() }?.let {
            opAttrs.add(nameAttr("job-name", it))
        }
        opAttrs.add(
            IppAttribute(
                "document-format",
                listOf(IppValue.TextVal(options.documentFormat, IppProtocol.TAG_MIME_MEDIA_TYPE)),
            ),
        )

        val jobAttrs = mutableListOf<IppAttribute>()
        if (options.copies > 1) {
            jobAttrs.add(IppAttribute("copies", listOf(IppValue.IntVal(options.copies))))
        }
        options.media?.takeIf { it.isNotBlank() }?.let {
            jobAttrs.add(keywordAttr("media", listOf(it)))
        }
        options.sides?.takeIf { it.isNotBlank() }?.let {
            jobAttrs.add(keywordAttr("sides", listOf(it)))
        }
        options.colorMode?.takeIf { it.isNotBlank() }?.let {
            jobAttrs.add(keywordAttr("print-color-mode", listOf(it)))
        }
        options.resolution?.let {
            jobAttrs.add(IppAttribute("printer-resolution", listOf(it)))
        }

        val groups = buildList {
            add(IppAttributeGroup(IppProtocol.TAG_OPERATION_ATTRIBUTES, opAttrs))
            if (jobAttrs.isNotEmpty()) {
                add(IppAttributeGroup(IppProtocol.TAG_JOB_ATTRIBUTES, jobAttrs))
            }
        }
        return IppMessage(
            code = IppProtocol.OP_PRINT_JOB,
            requestId = requestId,
            groups = groups,
        )
    }

    fun parseJobStatus(response: IppMessage, operationName: String): CupsJobStatus {
        requireSuccess(response, operationName)
        val group = response.group(IppProtocol.TAG_JOB_ATTRIBUTES)
            ?: throw IppProtocolException(response.code, "Missing job attributes group")
        val jobId = group.firstInt("job-id")
            ?: throw IppProtocolException(response.code, "Missing job-id in $operationName response")
        return CupsJobStatus(
            jobId = jobId,
            jobUri = group.firstString("job-uri"),
            state = group.firstInt("job-state") ?: IppProtocol.JOB_STATE_PENDING,
            stateReasons = group.strings("job-state-reasons"),
            stateMessage = group.firstString("job-state-message"),
        )
    }

    fun buildGetJobAttributes(requestId: Int, jobUri: String): IppMessage = IppMessage(
        code = IppProtocol.OP_GET_JOB_ATTRIBUTES,
        requestId = requestId,
        groups = listOf(
            IppAttributeGroup(
                tag = IppProtocol.TAG_OPERATION_ATTRIBUTES,
                attributes = listOf(
                    charsetAttr(),
                    languageAttr(),
                    uriAttr("job-uri", jobUri),
                    keywordAttr(
                        "requested-attributes",
                        listOf(
                            "job-id",
                            "job-uri",
                            "job-state",
                            "job-state-reasons",
                            "job-state-message",
                        ),
                    ),
                ),
            ),
        ),
    )

    fun buildGetJobAttributesByPrinter(
        requestId: Int,
        printerUri: String,
        jobId: Int,
    ): IppMessage = IppMessage(
        code = IppProtocol.OP_GET_JOB_ATTRIBUTES,
        requestId = requestId,
        groups = listOf(
            IppAttributeGroup(
                tag = IppProtocol.TAG_OPERATION_ATTRIBUTES,
                attributes = listOf(
                    charsetAttr(),
                    languageAttr(),
                    uriAttr("printer-uri", printerUri),
                    IppAttribute("job-id", listOf(IppValue.IntVal(jobId))),
                    keywordAttr(
                        "requested-attributes",
                        listOf(
                            "job-id",
                            "job-uri",
                            "job-state",
                            "job-state-reasons",
                            "job-state-message",
                        ),
                    ),
                ),
            ),
        ),
    )

    fun buildCancelJob(
        requestId: Int,
        jobUri: String,
        requestingUserName: String?,
    ): IppMessage {
        val attrs = mutableListOf(
            charsetAttr(),
            languageAttr(),
            uriAttr("job-uri", jobUri),
        )
        requestingUserName?.takeIf { it.isNotBlank() }?.let {
            attrs.add(nameAttr("requesting-user-name", it))
        }
        return IppMessage(
            code = IppProtocol.OP_CANCEL_JOB,
            requestId = requestId,
            groups = listOf(IppAttributeGroup(IppProtocol.TAG_OPERATION_ATTRIBUTES, attrs)),
        )
    }

    fun buildCancelJobByPrinter(
        requestId: Int,
        printerUri: String,
        jobId: Int,
        requestingUserName: String?,
    ): IppMessage {
        val attrs = mutableListOf(
            charsetAttr(),
            languageAttr(),
            uriAttr("printer-uri", printerUri),
            IppAttribute("job-id", listOf(IppValue.IntVal(jobId))),
        )
        requestingUserName?.takeIf { it.isNotBlank() }?.let {
            attrs.add(nameAttr("requesting-user-name", it))
        }
        return IppMessage(
            code = IppProtocol.OP_CANCEL_JOB,
            requestId = requestId,
            groups = listOf(IppAttributeGroup(IppProtocol.TAG_OPERATION_ATTRIBUTES, attrs)),
        )
    }

    fun parseCancelJob(response: IppMessage) {
        // Treat already-completed/canceled jobs cleanly if CUPS returns client-error-not-possible.
        if (response.isSuccess) return
        throw IppProtocolException(
            response.code,
            response.statusMessage ?: "Cancel-Job failed with 0x${response.code.toString(16)}",
        )
    }

    fun localEndpointUri(endpointPath: String): String {
        val clean = endpointPath.trimStart('/')
        return if (clean.isEmpty()) "ipp://localhost/" else "ipp://localhost/$clean"
    }

    fun localPrinterUri(queueName: String): String = "ipp://localhost/printers/$queueName"

    fun localJobUri(jobId: Int): String = "ipp://localhost/jobs/$jobId"

    fun parseMarkerColors(raw: String?): List<Long> {
        if (raw.isNullOrBlank() || raw.equals("none", ignoreCase = true)) return emptyList()
        return HEX_COLOR_REGEX.findAll(raw).mapNotNull { match ->
            match.groupValues[1].toLongOrNull(16)?.let { rgb -> 0xFF000000L or rgb }
        }.toList()
    }

    fun parsePrinterMarkers(group: IppAttributeGroup): List<PrinterMarker> {
        val names = group.strings("marker-names")
        val levels = group.ints("marker-levels")
        val lowLevels = group.ints("marker-low-levels")
        val highLevels = group.ints("marker-high-levels")
        val colors = group.strings("marker-colors")
        val types = group.strings("marker-types")

        val count = maxOf(names.size, levels.size)
        if (count == 0) return emptyList()

        return List(count) { idx ->
            val name = names.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
                ?: "Supply ${idx + 1}"
            val level = levels.getOrNull(idx) ?: MARKER_LEVEL_UNKNOWN
            val lowLevel = lowLevels.getOrNull(idx)?.takeIf { it >= 0 }
            val highLevel = highLevels.getOrNull(idx)?.takeIf { it > 0 } ?: 100
            val colorArgbValues = parseMarkerColors(colors.getOrNull(idx))
            val type = types.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
            PrinterMarker(
                name = name,
                level = level,
                lowLevel = lowLevel,
                highLevel = highLevel,
                colorArgbValues = colorArgbValues,
                type = type,
            )
        }
    }

    fun parsePrinterAlerts(reasons: List<String>): List<PrinterAlert> {
        val seen = HashSet<Pair<String, AlertSeverity>>()
        val alerts = mutableListOf<PrinterAlert>()
        for (raw in reasons) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val (base, explicitSeverity) = splitReasonSuffix(trimmed.lowercase())
            if (base == "none") continue
            val severity = explicitSeverity ?: defaultSeverityForReason(base)
            val label = FRIENDLY_REASON_LABELS[base] ?: formatFallbackReason(base)
            if (seen.add(label to severity)) {
                alerts.add(PrinterAlert(rawReason = trimmed, label = label, severity = severity))
            }
        }
        return alerts.sortedBy { it.severity.ordinal }
    }

    //#region Helpers
    private fun splitReasonSuffix(reason: String): Pair<String, AlertSeverity?> = when {
        reason.endsWith("-error") -> reason.removeSuffix("-error") to AlertSeverity.ERROR
        reason.endsWith("-warning") -> reason.removeSuffix("-warning") to AlertSeverity.WARNING
        reason.endsWith("-report") -> reason.removeSuffix("-report") to AlertSeverity.INFO
        else -> reason to null
    }

    private fun defaultSeverityForReason(base: String): AlertSeverity = when {
        base in ERROR_REASONS -> AlertSeverity.ERROR
        base in WARNING_REASONS -> AlertSeverity.WARNING
        else -> AlertSeverity.INFO
    }

    private fun formatFallbackReason(base: String): String =
        base.replace('-', ' ').trim().replaceFirstChar { it.uppercaseChar() }

    private val HEX_COLOR_REGEX = Regex("#([0-9a-fA-F]{6})")
    private const val MARKER_LEVEL_UNKNOWN = -2

    private val FRIENDLY_REASON_LABELS: Map<String, String> = mapOf(
        "marker-supply-low" to "Ink low",
        "marker-supply-empty" to "Ink empty",
        "toner-low" to "Toner low",
        "toner-empty" to "Toner empty",
        "media-low" to "Paper low",
        "media-empty" to "Out of paper",
        "media-needed" to "Load paper",
        "media-jam" to "Paper jam",
        "door-open" to "Door open",
        "cover-open" to "Cover open",
        "interlock-open" to "Cover open",
        "offline" to "Printer offline",
        "paused" to "Printer paused",
        "moving-to-paused" to "Pausing printer",
        "stopped-partly" to "Printer stopped",
        "connecting-to-device" to "Connecting to printer",
        "timed-out" to "Printer timed out",
        "spool-area-full" to "Printer memory full",
        "marker-waste-almost-full" to "Waste ink almost full",
        "marker-waste-full" to "Waste ink full",
    )

    private val ERROR_REASONS: Set<String> = setOf(
        "marker-supply-empty",
        "toner-empty",
        "media-empty",
        "media-needed",
        "media-jam",
        "door-open",
        "cover-open",
        "interlock-open",
        "offline",
        "stopped-partly",
        "shutdown",
        "spool-area-full",
        "marker-waste-full",
    )

    private val WARNING_REASONS: Set<String> = setOf(
        "marker-supply-low",
        "toner-low",
        "media-low",
        "paused",
        "moving-to-paused",
        "connecting-to-device",
        "timed-out",
        "marker-waste-almost-full",
    )
    private fun requireSuccess(response: IppMessage, operationName: String) {
        if (!response.isSuccess) {
            val detail = response.statusMessage ?: "status 0x${response.code.toString(16)}"
            throw IppProtocolException(response.code, "$operationName failed: $detail")
        }
    }

    private fun charsetAttr(): IppAttribute =
        IppAttribute("attributes-charset", listOf(IppValue.TextVal("utf-8", IppProtocol.TAG_CHARSET)))

    private fun languageAttr(): IppAttribute = IppAttribute(
        "attributes-natural-language",
        listOf(IppValue.TextVal("en", IppProtocol.TAG_NATURAL_LANGUAGE)),
    )

    private fun uriAttr(name: String, uri: String): IppAttribute =
        IppAttribute(name, listOf(IppValue.TextVal(uri, IppProtocol.TAG_URI)))

    private fun nameAttr(name: String, value: String): IppAttribute =
        IppAttribute(name, listOf(IppValue.TextVal(value, IppProtocol.TAG_NAME_WITHOUT_LANGUAGE)))

    private fun keywordAttr(name: String, values: List<String>): IppAttribute =
        IppAttribute(name, values.map { IppValue.TextVal(it, IppProtocol.TAG_KEYWORD) })

    private fun extractQueueNameFromUri(uri: String): String? {
        val path = runCatching { URI(uri).path }.getOrNull() ?: return null
        val prefix = "/printers/"
        val idx = path.indexOf(prefix)
        if (idx < 0) return null
        return path.substring(idx + prefix.length).trim('/').takeIf { it.isNotEmpty() }
    }
    //#endregion
}

data class CupsPrinterSummary(
    val queueName: String,
    val displayName: String,
    val location: String?,
    val makeAndModel: String?,
    val state: Int,
    val stateReasons: List<String>,
    val isAcceptingJobs: Boolean,
    val markers: List<PrinterMarker> = emptyList(),
    val alerts: List<PrinterAlert> = emptyList(),
    val endpointPath: String = "/printers/$queueName",
) {
    val isCupsQueue: Boolean
        get() = endpointPath.startsWith("/printers/")
}

data class CupsPrinterAttributes(
    val queueName: String,
    val displayName: String,
    val location: String?,
    val makeAndModel: String?,
    val state: Int,
    val stateReasons: List<String>,
    val isAcceptingJobs: Boolean,
    val mediaSupported: List<String>,
    val mediaDefault: String?,
    val colorModesSupported: List<String>,
    val colorModeDefault: String?,
    val colorSupported: Boolean,
    val sidesSupported: List<String>,
    val sidesDefault: String?,
    val resolutionsSupported: List<IppValue.ResolutionVal>,
    val resolutionDefault: IppValue.ResolutionVal?,
    val documentFormatsSupported: List<String>,
    val copiesRange: IppValue.RangeVal?,
    val topMarginsHundredthsMm: List<Int>,
    val bottomMarginsHundredthsMm: List<Int>,
    val leftMarginsHundredthsMm: List<Int>,
    val rightMarginsHundredthsMm: List<Int>,
    val markers: List<PrinterMarker> = emptyList(),
    val alerts: List<PrinterAlert> = emptyList(),
    val endpointPath: String = "/printers/$queueName",
) {
    val isCupsQueue: Boolean
        get() = endpointPath.startsWith("/printers/")

    fun toSummary(): CupsPrinterSummary = CupsPrinterSummary(
        queueName = queueName,
        displayName = displayName,
        location = location,
        makeAndModel = makeAndModel,
        state = state,
        stateReasons = stateReasons,
        isAcceptingJobs = isAcceptingJobs,
        markers = markers,
        alerts = alerts,
        endpointPath = endpointPath,
    )
}

data class PrinterMarker(
    val name: String,
    val level: Int,
    val lowLevel: Int?,
    val highLevel: Int = 100,
    val colorArgbValues: List<Long> = emptyList(),
    val type: String? = null,
) {
    val isUnknown: Boolean
        get() = level < 0

    val percent: Int?
        get() = if (level < 0 || highLevel <= 0) {
            null
        } else {
            ((level * 100L) / highLevel).toInt().coerceIn(0, 100)
        }

    val isLow: Boolean
        get() = !isUnknown && lowLevel != null && level <= lowLevel
}

enum class AlertSeverity {
    ERROR,
    WARNING,
    INFO,
}

data class PrinterAlert(
    val rawReason: String,
    val label: String,
    val severity: AlertSeverity,
)

data class PrintJobOptions(
    val jobName: String? = null,
    val requestingUserName: String? = null,
    val documentFormat: String = "application/pdf",
    val copies: Int = 1,
    val media: String? = null,
    val sides: String? = null,
    val colorMode: String? = null,
    val resolution: IppValue.ResolutionVal? = null,
)

data class CupsJobStatus(
    val jobId: Int,
    val jobUri: String?,
    val state: Int,
    val stateReasons: List<String>,
    val stateMessage: String?,
) {
    val isTerminal: Boolean
        get() = state == IppProtocol.JOB_STATE_COMPLETED ||
            state == IppProtocol.JOB_STATE_CANCELED ||
            state == IppProtocol.JOB_STATE_ABORTED
}

class IppProtocolException(
    val statusCode: Int,
    message: String,
) : Exception(message)
