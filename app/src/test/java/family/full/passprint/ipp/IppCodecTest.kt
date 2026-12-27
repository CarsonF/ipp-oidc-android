package family.full.passprint.ipp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IppCodecTest {
    @Test
    fun roundTripsAllValueTypesAndDocumentPayload() {
        val pdfBytes = "%PDF-1.7\nhello\n%%EOF\n".toByteArray()
        val original = IppMessage(
            versionMajor = 2,
            versionMinor = 0,
            code = IppProtocol.OP_PRINT_JOB,
            requestId = 42,
            groups = listOf(
                IppAttributeGroup(
                    tag = IppProtocol.TAG_OPERATION_ATTRIBUTES,
                    attributes = listOf(
                        IppAttribute(
                            "attributes-charset",
                            listOf(IppValue.TextVal("utf-8", IppProtocol.TAG_CHARSET)),
                        ),
                        IppAttribute(
                            "attributes-natural-language",
                            listOf(IppValue.TextVal("en", IppProtocol.TAG_NATURAL_LANGUAGE)),
                        ),
                        IppAttribute(
                            "printer-uri",
                            listOf(IppValue.TextVal("ipp://localhost/printers/Canon_MX490", IppProtocol.TAG_URI)),
                        ),
                    ),
                ),
                IppAttributeGroup(
                    tag = IppProtocol.TAG_JOB_ATTRIBUTES,
                    attributes = listOf(
                        IppAttribute("copies", listOf(IppValue.IntVal(2))),
                        IppAttribute("color-supported", listOf(IppValue.BoolVal(true))),
                        IppAttribute(
                            "printer-state",
                            listOf(IppValue.IntVal(IppProtocol.PRINTER_STATE_IDLE, IppProtocol.TAG_ENUM)),
                        ),
                        IppAttribute(
                            "printer-resolution",
                            listOf(IppValue.ResolutionVal(600, 600, IppProtocol.UNIT_DPI)),
                        ),
                        IppAttribute("copies-supported", listOf(IppValue.RangeVal(1, 999))),
                        IppAttribute(
                            "media-supported",
                            listOf(
                                IppValue.TextVal("na_letter_8.5x11in", IppProtocol.TAG_KEYWORD),
                                IppValue.TextVal("iso_a4_210x297mm", IppProtocol.TAG_KEYWORD),
                            ),
                        ),
                        IppAttribute(
                            "media-col",
                            listOf(
                                IppValue.CollectionVal(
                                    listOf(
                                        IppAttribute(
                                            "media-size",
                                            listOf(
                                                IppValue.CollectionVal(
                                                    listOf(
                                                        IppAttribute("x-dimension", listOf(IppValue.IntVal(21590))),
                                                        IppAttribute("y-dimension", listOf(IppValue.IntVal(27940))),
                                                    ),
                                                ),
                                            ),
                                        ),
                                        IppAttribute("media-top-margin", listOf(IppValue.IntVal(0))),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            documentData = pdfBytes,
        )

        val encoded = IppCodec.encode(original)
        val decoded = IppCodec.decode(encoded)

        assertEquals(original, decoded)
        assertArrayEquals(pdfBytes, decoded.documentData)
        val jobGroup = decoded.group(IppProtocol.TAG_JOB_ATTRIBUTES)!!
        assertEquals(listOf("na_letter_8.5x11in", "iso_a4_210x297mm"), jobGroup.strings("media-supported"))
        assertEquals(2, jobGroup.firstInt("copies"))
        assertEquals(true, jobGroup.firstBoolean("color-supported"))
        assertEquals(IppValue.RangeVal(1, 999), jobGroup.firstRange("copies-supported"))
        val mediaCol = jobGroup.attribute("media-col")!!.values.single() as IppValue.CollectionVal
        assertEquals(2, mediaCol.members.size)
        assertEquals("media-size", mediaCol.members[0].name)
    }

    @Test
    fun parsesCupsGetPrintersResponseWithMultipleQueues() {
        val response = IppMessage(
            code = IppProtocol.STATUS_SUCCESSFUL_OK,
            requestId = 1,
            groups = listOf(
                IppAttributeGroup(
                    tag = IppProtocol.TAG_OPERATION_ATTRIBUTES,
                    attributes = listOf(
                        IppAttribute("attributes-charset", listOf(IppValue.TextVal("utf-8", IppProtocol.TAG_CHARSET))),
                        IppAttribute("attributes-natural-language", listOf(IppValue.TextVal("en", IppProtocol.TAG_NATURAL_LANGUAGE))),
                    ),
                ),
                IppAttributeGroup(
                    tag = IppProtocol.TAG_PRINTER_ATTRIBUTES,
                    attributes = listOf(
                        IppAttribute("printer-name", listOf(IppValue.TextVal("Canon_MX490", IppProtocol.TAG_NAME_WITHOUT_LANGUAGE))),
                        IppAttribute("printer-info", listOf(IppValue.TextVal("Canon MX490", IppProtocol.TAG_TEXT_WITHOUT_LANGUAGE))),
                        IppAttribute("printer-location", listOf(IppValue.TextVal("Office", IppProtocol.TAG_TEXT_WITHOUT_LANGUAGE))),
                        IppAttribute("printer-state", listOf(IppValue.IntVal(IppProtocol.PRINTER_STATE_IDLE, IppProtocol.TAG_ENUM))),
                        IppAttribute("printer-is-accepting-jobs", listOf(IppValue.BoolVal(true))),
                    ),
                ),
                IppAttributeGroup(
                    tag = IppProtocol.TAG_PRINTER_ATTRIBUTES,
                    attributes = listOf(
                        IppAttribute("printer-uri-supported", listOf(IppValue.TextVal("ipp://localhost:631/printers/Label_Writer", IppProtocol.TAG_URI))),
                        IppAttribute("printer-state", listOf(IppValue.IntVal(IppProtocol.PRINTER_STATE_STOPPED, IppProtocol.TAG_ENUM))),
                        IppAttribute("printer-is-accepting-jobs", listOf(IppValue.BoolVal(false))),
                    ),
                ),
            ),
        )

        val decoded = IppCodec.decode(IppCodec.encode(response))
        val printers = IppOperations.parseCupsGetPrinters(decoded)

        assertEquals(2, printers.size)
        assertEquals("Canon_MX490", printers[0].queueName)
        assertEquals("Canon MX490", printers[0].displayName)
        assertEquals("Office", printers[0].location)
        assertTrue(printers[0].isAcceptingJobs)
        assertEquals("Label_Writer", printers[1].queueName)
        assertFalse(printers[1].isAcceptingJobs)
    }

    @Test
    fun parsesEmptyQueueListOnClientErrorNotFound() {
        val response = IppMessage(
            code = IppProtocol.STATUS_CLIENT_ERROR_NOT_FOUND,
            requestId = 2,
            groups = emptyList(),
        )
        assertTrue(IppOperations.parseCupsGetPrinters(response).isEmpty())
    }

    @Test
    fun buildsValidPrintJobAndJobOperations() {
        val printJob = IppOperations.buildPrintJobHeader(
            requestId = 7,
            printerUri = IppOperations.localPrinterUri("Canon_MX490"),
            options = PrintJobOptions(
                jobName = "Invoice.pdf",
                requestingUserName = "alice",
                copies = 3,
                media = "na_letter_8.5x11in",
                sides = "one-sided",
                colorMode = "color",
                resolution = IppValue.ResolutionVal(600, 600),
            ),
        )
        val opGroup = printJob.group(IppProtocol.TAG_OPERATION_ATTRIBUTES)!!
        assertEquals("attributes-charset", opGroup.attributes[0].name)
        assertEquals("attributes-natural-language", opGroup.attributes[1].name)
        assertEquals("printer-uri", opGroup.attributes[2].name)
        assertEquals("application/pdf", opGroup.firstString("document-format"))
        assertEquals("alice", opGroup.firstString("requesting-user-name"))

        val jobGroup = printJob.group(IppProtocol.TAG_JOB_ATTRIBUTES)!!
        assertEquals(3, jobGroup.firstInt("copies"))
        assertEquals("na_letter_8.5x11in", jobGroup.firstString("media"))
        assertEquals("color", jobGroup.firstString("print-color-mode"))

        val cancel = IppOperations.buildCancelJob(
            requestId = 8,
            jobUri = IppOperations.localJobUri(99),
            requestingUserName = "alice",
        )
        assertEquals(IppProtocol.OP_CANCEL_JOB, cancel.code)
        assertEquals("ipp://localhost/jobs/99", cancel.group(IppProtocol.TAG_OPERATION_ATTRIBUTES)!!.firstString("job-uri"))
    }
}
