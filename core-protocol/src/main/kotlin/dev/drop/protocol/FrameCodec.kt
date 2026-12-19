package dev.drop.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets

/**
 * Streaming binary frame encoder/decoder for DROP v1.
 *
 * Frame layout (big-endian):
 *   [4B magic="DRP1"][1B version=1][1B type][2B flags][4B payloadLength][payloadBytes...]
 *
 * For CHUNK_DATA, payload bytes are streamed directly from/into the caller's reusable buffer
 * so large transfers (1 GB - 10 GB) avoid per-chunk heap allocations.
 */
object FrameCodec {

    fun writeFrame(out: DataOutputStream, frame: DropFrame, flush: Boolean = true) {
        when (frame) {
            is DropFrame.ChunkData -> {
                val payloadLen = ProtocolConstants.CHUNK_HEADER_BYTES + frame.header.dataLength
                writeHeader(out, FrameType.CHUNK_DATA, flags = 0, payloadLength = payloadLen)
                out.writeInt(frame.header.fileIndex)
                out.writeInt(frame.header.chunkIndex)
                out.writeLong(frame.header.offset)
                out.writeInt(frame.header.dataLength)
                out.write(frame.header.sha256)
                out.write(frame.buffer, frame.bufferOffset, frame.header.dataLength)
            }

            else -> {
                val payload = encodeControlPayload(frame)
                if (payload.size > ProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES) {
                    throw ProtocolException("Control frame payload too large: ${payload.size}")
                }
                writeHeader(out, frame.type, flags = 0, payloadLength = payload.size)
                out.write(payload)
            }
        }
        if (flush) out.flush()
    }

    fun readFrame(
        input: DataInputStream,
        reusableChunkBuffer: ByteArray? = null,
    ): DropFrame {
        val magic = input.readInt()
        if (magic != ProtocolConstants.MAGIC) {
            throw ProtocolException("Invalid frame magic: 0x${magic.toUInt().toString(16)}")
        }
        val version = input.readByte()
        if (version != ProtocolConstants.PROTOCOL_VERSION) {
            throw ProtocolException("Unsupported protocol version: $version")
        }
        val type = FrameType.fromCode(input.readByte())
        @Suppress("UNUSED_VARIABLE")
        val flags = input.readUnsignedShort()
        val payloadLen = input.readInt()
        if (payloadLen < 0) {
            throw ProtocolException("Negative payload length: $payloadLen")
        }

        if (type == FrameType.CHUNK_DATA) {
            val maxAllowed = ProtocolConstants.CHUNK_HEADER_BYTES + ProtocolConstants.MAX_CHUNK_SIZE
            if (payloadLen < ProtocolConstants.CHUNK_HEADER_BYTES || payloadLen > maxAllowed) {
                throw ProtocolException("Invalid CHUNK_DATA payload length: $payloadLen")
            }
            val fileIndex = input.readInt()
            val chunkIndex = input.readInt()
            val offset = input.readLong()
            val dataLen = input.readInt()
            if (dataLen < 0 || ProtocolConstants.CHUNK_HEADER_BYTES + dataLen != payloadLen) {
                throw ProtocolException("CHUNK_DATA length mismatch: header=$dataLen framePayload=$payloadLen")
            }
            val sha256 = ByteArray(ProtocolConstants.SHA256_BYTES)
            input.readFully(sha256)
            val targetBuf = if (reusableChunkBuffer != null && reusableChunkBuffer.size >= dataLen) {
                reusableChunkBuffer
            } else {
                ByteArray(dataLen)
            }
            if (dataLen > 0) {
                input.readFully(targetBuf, 0, dataLen)
            }
            return DropFrame.ChunkData(
                header = DropFrame.ChunkHeader(fileIndex, chunkIndex, offset, dataLen, sha256),
                buffer = targetBuf,
                bufferOffset = 0,
            )
        }

        if (payloadLen > ProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES) {
            throw ProtocolException("Control frame exceeds max payload: $payloadLen")
        }
        val payload = ByteArray(payloadLen)
        if (payloadLen > 0) {
            input.readFully(payload)
        }
        return decodeControlPayload(type, payload)
    }

    private fun writeHeader(out: DataOutputStream, type: FrameType, flags: Int, payloadLength: Int) {
        out.writeInt(ProtocolConstants.MAGIC)
        out.writeByte(ProtocolConstants.PROTOCOL_VERSION.toInt())
        out.writeByte(type.code.toInt())
        out.writeShort(flags)
        out.writeInt(payloadLength)
    }

    private fun encodeControlPayload(frame: DropFrame): ByteArray {
        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)
        when (frame) {
            is DropFrame.Hello -> {
                out.writeInt(frame.protocolVersion)
                writeString(out, frame.deviceName)
                out.writeInt(frame.capabilities)
                out.writeInt(frame.preferredChunkSize)
            }

            is DropFrame.Manifest -> {
                out.write(frame.transferId)
                out.writeInt(frame.chunkSizeBytes)
                out.writeByte(frame.compression.code.toInt())
                out.writeInt(frame.files.size)
                for (f in frame.files) {
                    out.writeInt(f.fileIndex)
                    writeString(out, f.relativePath)
                    out.writeLong(f.sizeBytes)
                    out.writeInt(f.chunkCount)
                    writeString(out, f.mimeType)
                }
            }

            is DropFrame.ManifestAck -> {
                out.writeBoolean(frame.accepted)
                writeString(out, frame.rejectReason)
                val resume = frame.resumeState
                out.writeBoolean(resume != null)
                if (resume != null) {
                    ResumeStateCodec.writeTo(resume, out)
                }
            }

            is DropFrame.ChunkAck -> {
                out.writeInt(frame.fileIndex)
                out.writeInt(frame.chunkIndex)
                out.writeByte(frame.status.code.toInt())
            }

            is DropFrame.TransferComplete -> {
                out.write(frame.transferId)
                out.writeInt(frame.totalFiles)
                out.writeLong(frame.totalBytes)
            }

            is DropFrame.Cancel -> {
                out.writeInt(frame.code)
                writeString(out, frame.reason)
            }

            is DropFrame.ErrorFrame -> {
                out.writeInt(frame.code)
                writeString(out, frame.message)
            }

            is DropFrame.ChunkData -> error("Handled directly in writeFrame")
        }
        return baos.toByteArray()
    }

    private fun decodeControlPayload(type: FrameType, payload: ByteArray): DropFrame {
        val input = DataInputStream(ByteArrayInputStream(payload))
        return when (type) {
            FrameType.HELLO -> DropFrame.Hello(
                protocolVersion = input.readInt(),
                deviceName = readString(input),
                capabilities = input.readInt(),
                preferredChunkSize = input.readInt(),
            )

            FrameType.MANIFEST -> {
                val transferId = ByteArray(ProtocolConstants.TRANSFER_ID_BYTES)
                input.readFully(transferId)
                val chunkSize = input.readInt()
                val compression = CompressionMode.fromCode(input.readByte())
                val count = input.readInt()
                if (count <= 0 || count > DropFrame.Manifest.MAX_MANIFEST_FILES) {
                    throw ProtocolException("Invalid manifest file count: $count")
                }
                val files = ArrayList<DropFrame.FileEntry>(count)
                repeat(count) {
                    files.add(
                        DropFrame.FileEntry(
                            fileIndex = input.readInt(),
                            relativePath = readString(input),
                            sizeBytes = input.readLong(),
                            chunkCount = input.readInt(),
                            mimeType = readString(input),
                        ),
                    )
                }
                try {
                    DropFrame.Manifest(transferId, chunkSize, compression, files)
                } catch (e: IllegalArgumentException) {
                    throw ProtocolException(e.message ?: "Invalid manifest", e)
                }
            }

            FrameType.MANIFEST_ACK -> {
                val accepted = input.readBoolean()
                val reason = readString(input)
                val hasResume = input.readBoolean()
                val resume = if (hasResume) ResumeStateCodec.readFrom(input) else null
                DropFrame.ManifestAck(accepted, reason, resume)
            }

            FrameType.CHUNK_ACK -> DropFrame.ChunkAck(
                fileIndex = input.readInt(),
                chunkIndex = input.readInt(),
                status = ChunkAckStatus.fromCode(input.readByte()),
            )

            FrameType.TRANSFER_COMPLETE -> {
                val transferId = ByteArray(ProtocolConstants.TRANSFER_ID_BYTES)
                input.readFully(transferId)
                DropFrame.TransferComplete(
                    transferId = transferId,
                    totalFiles = input.readInt(),
                    totalBytes = input.readLong(),
                )
            }

            FrameType.CANCEL -> DropFrame.Cancel(
                code = input.readInt(),
                reason = readString(input),
            )

            FrameType.ERROR -> DropFrame.ErrorFrame(
                code = input.readInt(),
                message = readString(input),
            )

            FrameType.CHUNK_DATA -> error("Handled directly in readFrame")
        }
    }

    private fun writeString(out: DataOutputStream, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun readString(input: DataInputStream): String {
        val len = input.readInt()
        if (len < 0 || len > 65_536) {
            throw ProtocolException("Invalid UTF-8 string length: $len")
        }
        if (len == 0) return ""
        val bytes = ByteArray(len)
        input.readFully(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }
}
