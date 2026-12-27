package family.full.ippoidc.ipp

/** IPP 2.0 wire constants (RFC 8010 / RFC 8011 + CUPS extensions). */
object IppProtocol {
    const val VERSION_MAJOR: Int = 2
    const val VERSION_MINOR: Int = 0
    const val CONTENT_TYPE: String = "application/ipp"

    //#region Operations
    const val OP_PRINT_JOB: Int = 0x0002
    const val OP_CANCEL_JOB: Int = 0x0008
    const val OP_GET_JOB_ATTRIBUTES: Int = 0x0009
    const val OP_GET_PRINTER_ATTRIBUTES: Int = 0x000B
    const val OP_CUPS_GET_PRINTERS: Int = 0x4002
    //#endregion

    //#region Delimiter tags
    const val TAG_OPERATION_ATTRIBUTES: Int = 0x01
    const val TAG_JOB_ATTRIBUTES: Int = 0x02
    const val TAG_END_OF_ATTRIBUTES: Int = 0x03
    const val TAG_PRINTER_ATTRIBUTES: Int = 0x04
    const val TAG_UNSUPPORTED_ATTRIBUTES: Int = 0x05
    //#endregion

    //#region Value tags
    const val TAG_UNSUPPORTED: Int = 0x10
    const val TAG_UNKNOWN: Int = 0x12
    const val TAG_NO_VALUE: Int = 0x13
    const val TAG_INTEGER: Int = 0x21
    const val TAG_BOOLEAN: Int = 0x22
    const val TAG_ENUM: Int = 0x23
    const val TAG_OCTET_STRING: Int = 0x30
    const val TAG_DATE_TIME: Int = 0x31
    const val TAG_RESOLUTION: Int = 0x32
    const val TAG_RANGE_OF_INTEGER: Int = 0x33
    const val TAG_BEG_COLLECTION: Int = 0x34
    const val TAG_TEXT_WITH_LANGUAGE: Int = 0x35
    const val TAG_NAME_WITH_LANGUAGE: Int = 0x36
    const val TAG_END_COLLECTION: Int = 0x37
    const val TAG_TEXT_WITHOUT_LANGUAGE: Int = 0x41
    const val TAG_NAME_WITHOUT_LANGUAGE: Int = 0x42
    const val TAG_KEYWORD: Int = 0x44
    const val TAG_URI: Int = 0x45
    const val TAG_URI_SCHEME: Int = 0x46
    const val TAG_CHARSET: Int = 0x47
    const val TAG_NATURAL_LANGUAGE: Int = 0x48
    const val TAG_MIME_MEDIA_TYPE: Int = 0x49
    const val TAG_MEMBER_ATTR_NAME: Int = 0x4A
    //#endregion

    //#region Resolution units
    const val UNIT_DPI: Int = 3
    const val UNIT_DPCM: Int = 4
    //#endregion

    //#region Status codes
    const val STATUS_SUCCESSFUL_OK: Int = 0x0000
    const val STATUS_SUCCESSFUL_OK_IGNORED: Int = 0x0001
    const val STATUS_CLIENT_ERROR_BAD_REQUEST: Int = 0x0400
    const val STATUS_CLIENT_ERROR_NOT_FOUND: Int = 0x0406
    const val STATUS_SERVER_ERROR_OPERATION_NOT_SUPPORTED: Int = 0x0501

    fun isSuccess(statusCode: Int): Boolean = statusCode in 0x0000..0x00FF
    //#endregion

    //#region Printer and job states
    const val PRINTER_STATE_IDLE: Int = 3
    const val PRINTER_STATE_PROCESSING: Int = 4
    const val PRINTER_STATE_STOPPED: Int = 5

    const val JOB_STATE_PENDING: Int = 3
    const val JOB_STATE_PENDING_HELD: Int = 4
    const val JOB_STATE_PROCESSING: Int = 5
    const val JOB_STATE_PROCESSING_STOPPED: Int = 6
    const val JOB_STATE_CANCELED: Int = 7
    const val JOB_STATE_ABORTED: Int = 8
    const val JOB_STATE_COMPLETED: Int = 9
    //#endregion
}
