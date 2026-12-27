package family.full.passprint.ipp

/** Decoded or outgoing IPP 2.0 message with attribute groups and optional trailing document bytes. */
data class IppMessage(
    val versionMajor: Int = IppProtocol.VERSION_MAJOR,
    val versionMinor: Int = IppProtocol.VERSION_MINOR,
    val code: Int,
    val requestId: Int,
    val groups: List<IppAttributeGroup>,
    val documentData: ByteArray = ByteArray(0),
) {
    val isSuccess: Boolean
        get() = IppProtocol.isSuccess(code)

    val statusMessage: String?
        get() = group(IppProtocol.TAG_OPERATION_ATTRIBUTES)?.firstString("status-message")

    fun group(tag: Int): IppAttributeGroup? = groups.firstOrNull { it.tag == tag }

    fun groupsWithTag(tag: Int): List<IppAttributeGroup> = groups.filter { it.tag == tag }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IppMessage) return false
        return versionMajor == other.versionMajor &&
            versionMinor == other.versionMinor &&
            code == other.code &&
            requestId == other.requestId &&
            groups == other.groups &&
            documentData.contentEquals(other.documentData)
    }

    override fun hashCode(): Int {
        var result = versionMajor
        result = 31 * result + versionMinor
        result = 31 * result + code
        result = 31 * result + requestId
        result = 31 * result + groups.hashCode()
        result = 31 * result + documentData.contentHashCode()
        return result
    }
}

data class IppAttributeGroup(
    val tag: Int,
    val attributes: List<IppAttribute>,
) {
    fun attribute(name: String): IppAttribute? = attributes.firstOrNull { it.name == name }

    fun firstString(name: String): String? = attribute(name)?.values?.firstOrNull()?.asString()

    fun strings(name: String): List<String> =
        attribute(name)?.values?.mapNotNull { it.asString() }.orEmpty()

    fun firstInt(name: String): Int? = attribute(name)?.values?.firstOrNull()?.asInt()

    fun ints(name: String): List<Int> =
        attribute(name)?.values?.mapNotNull { it.asInt() }.orEmpty()

    fun firstBoolean(name: String): Boolean? = attribute(name)?.values?.firstOrNull()?.asBoolean()

    fun firstResolution(name: String): IppValue.ResolutionVal? =
        attribute(name)?.values?.firstOrNull() as? IppValue.ResolutionVal

    fun resolutions(name: String): List<IppValue.ResolutionVal> =
        attribute(name)?.values?.filterIsInstance<IppValue.ResolutionVal>().orEmpty()

    fun firstRange(name: String): IppValue.RangeVal? =
        attribute(name)?.values?.firstOrNull() as? IppValue.RangeVal
}

data class IppAttribute(
    val name: String,
    val values: List<IppValue>,
)

sealed interface IppValue {
    val tag: Int

    fun asString(): String? = null
    fun asInt(): Int? = null
    fun asBoolean(): Boolean? = null

    data class IntVal(val value: Int, override val tag: Int = IppProtocol.TAG_INTEGER) : IppValue {
        override fun asInt(): Int = value
    }

    data class BoolVal(val value: Boolean) : IppValue {
        override val tag: Int = IppProtocol.TAG_BOOLEAN
        override fun asBoolean(): Boolean = value
    }

    data class TextVal(val value: String, override val tag: Int) : IppValue {
        override fun asString(): String = value
    }

    data class ResolutionVal(
        val crossFeed: Int,
        val feed: Int,
        val units: Int = IppProtocol.UNIT_DPI,
    ) : IppValue {
        override val tag: Int = IppProtocol.TAG_RESOLUTION

        fun horizontalDpi(): Int = toDpi(crossFeed, units)
        fun verticalDpi(): Int = toDpi(feed, units)
    }

    data class RangeVal(val lower: Int, val upper: Int) : IppValue {
        override val tag: Int = IppProtocol.TAG_RANGE_OF_INTEGER
    }

    data class CollectionVal(val members: List<IppAttribute>) : IppValue {
        override val tag: Int = IppProtocol.TAG_BEG_COLLECTION
    }

    data class OutOfBandVal(override val tag: Int) : IppValue

    data class BytesVal(val value: ByteArray, override val tag: Int) : IppValue {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is BytesVal) return false
            return tag == other.tag && value.contentEquals(other.value)
        }

        override fun hashCode(): Int = 31 * tag + value.contentHashCode()
    }
}

//#region Helpers
private fun toDpi(value: Int, units: Int): Int = when (units) {
    IppProtocol.UNIT_DPCM -> ((value * 254 + 50) / 100)
    else -> value
}
//#endregion
