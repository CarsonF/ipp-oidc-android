package family.full.passprint.ipp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets

/** Binary IPP 2.0 encoder and decoder. */
object IppCodec {
    fun encode(message: IppMessage): ByteArray {
        val out = ByteArrayOutputStream()
        val data = DataOutputStream(out)
        data.writeByte(message.versionMajor)
        data.writeByte(message.versionMinor)
        data.writeShort(message.code)
        data.writeInt(message.requestId)
        for (group in message.groups) {
            data.writeByte(group.tag)
            for (attr in group.attributes) {
                writeAttribute(data, attr.name, attr.values)
            }
        }
        data.writeByte(IppProtocol.TAG_END_OF_ATTRIBUTES)
        if (message.documentData.isNotEmpty()) {
            data.write(message.documentData)
        }
        data.flush()
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): IppMessage = decode(ByteArrayInputStream(bytes))

    fun decode(input: InputStream): IppMessage {
        val data = DataInputStream(input)
        val versionMajor = readUnsignedByte(data)
        val versionMinor = readUnsignedByte(data)
        val code = data.readUnsignedShort()
        val requestId = data.readInt()

        val groups = mutableListOf<IppAttributeGroup>()
        var currentGroupTag: Int? = null
        var currentAttrs = mutableListOf<MutableAttribute>()

        fun flushGroup() {
            val tag = currentGroupTag ?: return
            groups.add(
                IppAttributeGroup(
                    tag = tag,
                    attributes = currentAttrs.map { IppAttribute(it.name, it.values.toList()) },
                ),
            )
            currentAttrs = mutableListOf()
        }

        while (true) {
            val tag = readUnsignedByte(data)
            if (tag == IppProtocol.TAG_END_OF_ATTRIBUTES) {
                flushGroup()
                break
            }
            if (tag < 0x10) {
                flushGroup()
                currentGroupTag = tag
                continue
            }
            if (currentGroupTag == null) {
                throw IppCodecException("Attribute tag 0x${tag.toString(16)} before group delimiter")
            }
            val name = readLengthPrefixedString(data)
            val value = readValue(data, tag)
            if (name.isNotEmpty()) {
                currentAttrs.add(MutableAttribute(name, mutableListOf(value)))
            } else {
                val last = currentAttrs.lastOrNull()
                    ?: throw IppCodecException("Continuation value without preceding attribute name")
                last.values.add(value)
            }
        }

        val trailing = input.readBytes()
        return IppMessage(
            versionMajor = versionMajor,
            versionMinor = versionMinor,
            code = code,
            requestId = requestId,
            groups = groups,
            documentData = trailing,
        )
    }

    //#region Encoding helpers
    private fun writeAttribute(data: DataOutputStream, name: String, values: List<IppValue>) {
        if (values.isEmpty()) return
        for ((index, value) in values.withIndex()) {
            val itemName = if (index == 0) name else ""
            writeValueItem(data, itemName, value)
        }
    }

    private fun writeValueItem(data: DataOutputStream, name: String, value: IppValue) {
        when (value) {
            is IppValue.CollectionVal -> {
                data.writeByte(IppProtocol.TAG_BEG_COLLECTION)
                writeLengthPrefixedString(data, name)
                data.writeShort(0)
                for (member in value.members) {
                    data.writeByte(IppProtocol.TAG_MEMBER_ATTR_NAME)
                    data.writeShort(0)
                    writeLengthPrefixedString(data, member.name)
                    for (memberValue in member.values) {
                        writeValueItem(data, "", memberValue)
                    }
                }
                data.writeByte(IppProtocol.TAG_END_COLLECTION)
                data.writeShort(0)
                data.writeShort(0)
            }

            is IppValue.IntVal -> {
                data.writeByte(value.tag)
                writeLengthPrefixedString(data, name)
                data.writeShort(4)
                data.writeInt(value.value)
            }

            is IppValue.BoolVal -> {
                data.writeByte(value.tag)
                writeLengthPrefixedString(data, name)
                data.writeShort(1)
                data.writeByte(if (value.value) 1 else 0)
            }

            is IppValue.TextVal -> {
                val bytes = value.value.toByteArray(StandardCharsets.UTF_8)
                data.writeByte(value.tag)
                writeLengthPrefixedString(data, name)
                data.writeShort(bytes.size)
                data.write(bytes)
            }

            is IppValue.ResolutionVal -> {
                data.writeByte(value.tag)
                writeLengthPrefixedString(data, name)
                data.writeShort(9)
                data.writeInt(value.crossFeed)
                data.writeInt(value.feed)
                data.writeByte(value.units)
            }

            is IppValue.RangeVal -> {
                data.writeByte(value.tag)
                writeLengthPrefixedString(data, name)
                data.writeShort(8)
                data.writeInt(value.lower)
                data.writeInt(value.upper)
            }

            is IppValue.OutOfBandVal -> {
                data.writeByte(value.tag)
                writeLengthPrefixedString(data, name)
                data.writeShort(0)
            }

            is IppValue.BytesVal -> {
                data.writeByte(value.tag)
                writeLengthPrefixedString(data, name)
                data.writeShort(value.value.size)
                data.write(value.value)
            }
        }
    }

    private fun writeLengthPrefixedString(data: DataOutputStream, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        data.writeShort(bytes.size)
        data.write(bytes)
    }
    //#endregion

    //#region Decoding helpers
    private fun readValue(data: DataInputStream, tag: Int): IppValue {
        val raw = readLengthPrefixedBytes(data)
        return when (tag) {
            in 0x10..0x1F -> IppValue.OutOfBandVal(tag)
            IppProtocol.TAG_INTEGER, IppProtocol.TAG_ENUM -> {
                if (raw.size != 4) {
                    throw IppCodecException("Expected 4 bytes for int/enum, got ${raw.size}")
                }
                IppValue.IntVal(readIntBE(raw, 0), tag)
            }

            IppProtocol.TAG_BOOLEAN -> {
                if (raw.size != 1) {
                    throw IppCodecException("Expected 1 byte for boolean, got ${raw.size}")
                }
                IppValue.BoolVal(raw[0].toInt() != 0)
            }

            IppProtocol.TAG_RESOLUTION -> {
                if (raw.size != 9) {
                    throw IppCodecException("Expected 9 bytes for resolution, got ${raw.size}")
                }
                IppValue.ResolutionVal(
                    crossFeed = readIntBE(raw, 0),
                    feed = readIntBE(raw, 4),
                    units = raw[8].toInt() and 0xFF,
                )
            }

            IppProtocol.TAG_RANGE_OF_INTEGER -> {
                if (raw.size != 8) {
                    throw IppCodecException("Expected 8 bytes for rangeOfInteger, got ${raw.size}")
                }
                IppValue.RangeVal(lower = readIntBE(raw, 0), upper = readIntBE(raw, 4))
            }

            IppProtocol.TAG_BEG_COLLECTION -> readCollection(data)

            IppProtocol.TAG_TEXT_WITH_LANGUAGE, IppProtocol.TAG_NAME_WITH_LANGUAGE -> {
                IppValue.TextVal(extractWithLanguageText(raw), tag)
            }

            IppProtocol.TAG_TEXT_WITHOUT_LANGUAGE,
            IppProtocol.TAG_NAME_WITHOUT_LANGUAGE,
            IppProtocol.TAG_KEYWORD,
            IppProtocol.TAG_URI,
            IppProtocol.TAG_URI_SCHEME,
            IppProtocol.TAG_CHARSET,
            IppProtocol.TAG_NATURAL_LANGUAGE,
            IppProtocol.TAG_MIME_MEDIA_TYPE,
            -> IppValue.TextVal(String(raw, StandardCharsets.UTF_8), tag)

            else -> IppValue.BytesVal(raw, tag)
        }
    }

    private fun readCollection(data: DataInputStream): IppValue.CollectionVal {
        val members = mutableListOf<MutableAttribute>()
        while (true) {
            val tag = readUnsignedByte(data)
            val name = readLengthPrefixedString(data)
            if (tag == IppProtocol.TAG_END_COLLECTION) {
                // Consume empty end-of-collection value.
                readLengthPrefixedBytes(data)
                break
            }
            if (tag == IppProtocol.TAG_MEMBER_ATTR_NAME) {
                val memberName = String(readLengthPrefixedBytes(data), StandardCharsets.UTF_8)
                members.add(MutableAttribute(memberName, mutableListOf()))
            } else {
                val memberValue = readValue(data, tag)
                val current = members.lastOrNull()
                    ?: throw IppCodecException(
                        "Collection value (name='$name') before memberAttrName",
                    )
                current.values.add(memberValue)
            }
        }
        return IppValue.CollectionVal(
            members = members.map { IppAttribute(it.name, it.values.toList()) },
        )
    }

    private fun extractWithLanguageText(raw: ByteArray): String {
        if (raw.size < 4) return String(raw, StandardCharsets.UTF_8)
        val langLen = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
        val textLenOffset = 2 + langLen
        if (textLenOffset + 2 > raw.size) return String(raw, StandardCharsets.UTF_8)
        val textLen = ((raw[textLenOffset].toInt() and 0xFF) shl 8) or
            (raw[textLenOffset + 1].toInt() and 0xFF)
        val textStart = textLenOffset + 2
        if (textStart + textLen > raw.size) return String(raw, StandardCharsets.UTF_8)
        return String(raw, textStart, textLen, StandardCharsets.UTF_8)
    }

    private fun readUnsignedByte(data: DataInputStream): Int {
        val value = data.read()
        if (value < 0) throw EOFException("Unexpected EOF while reading IPP stream")
        return value
    }

    private fun readLengthPrefixedBytes(data: DataInputStream): ByteArray {
        val length = data.readUnsignedShort()
        val buf = ByteArray(length)
        data.readFully(buf)
        return buf
    }

    private fun readLengthPrefixedString(data: DataInputStream): String =
        String(readLengthPrefixedBytes(data), StandardCharsets.UTF_8)

    private fun readIntBE(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    private class MutableAttribute(
        val name: String,
        val values: MutableList<IppValue>,
    )
    //#endregion
}

class IppCodecException(message: String, cause: Throwable? = null) : IOException(message, cause)
