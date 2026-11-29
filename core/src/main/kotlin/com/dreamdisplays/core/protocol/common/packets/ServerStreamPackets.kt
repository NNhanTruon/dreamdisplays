@file:OptIn(ExperimentalSerializationApi::class)

package com.dreamdisplays.core.protocol.common.packets

import com.dreamdisplays.core.protocol.common.UuidSerializer
import com.dreamdisplays.core.protocol.common.ZERO_UUID
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber
import java.util.*

/** Server -> client notification that a host-decoded FFmpeg stream session has started for [id]. */
@Serializable
data class ServerStreamStart(
    @ProtoNumber(1) val id: @Serializable(UuidSerializer::class) UUID = ZERO_UUID,
    @ProtoNumber(2) val sessionId: Long = 0L,
    @ProtoNumber(3) val width: Int = 0,
    @ProtoNumber(4) val height: Int = 0,
    @ProtoNumber(5) val fps: Int = 15,
    @ProtoNumber(6) val sampleRate: Int = 44100,
    @ProtoNumber(7) val channels: Int = 2,
    @ProtoNumber(8) val durationMs: Long = 0L,
    @ProtoNumber(9) val isLive: Boolean = false,
    @ProtoNumber(10) val title: String = "",
) : DreamPacket

/** Server -> client decoded video frame (JPEG-encoded from host FFmpeg decoded frame). */
@Serializable
data class ServerVideoFrame(
    @ProtoNumber(1) val id: @Serializable(UuidSerializer::class) UUID = ZERO_UUID,
    @ProtoNumber(2) val sessionId: Long = 0L,
    @ProtoNumber(3) val timestampMs: Long = 0L,
    @ProtoNumber(4) val width: Int = 0,
    @ProtoNumber(5) val height: Int = 0,
    @ProtoNumber(6) val frameData: ByteArray = ByteArray(0),
) : DreamPacket {
    override fun equals(other: Any?): Boolean =
        other is ServerVideoFrame &&
            id == other.id &&
            sessionId == other.sessionId &&
            timestampMs == other.timestampMs &&
            width == other.width &&
            height == other.height &&
            frameData.contentEquals(other.frameData)

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + timestampMs.hashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + frameData.contentHashCode()
        return result
    }
}

/** Server -> client decoded audio chunk (IMA-ADPCM encoded 44.1 kHz stereo S16LE PCM from host FFmpeg). */
@Serializable
data class ServerAudioChunk(
    @ProtoNumber(1) val id: @Serializable(UuidSerializer::class) UUID = ZERO_UUID,
    @ProtoNumber(2) val sessionId: Long = 0L,
    @ProtoNumber(3) val timestampMs: Long = 0L,
    @ProtoNumber(4) val audioData: ByteArray = ByteArray(0),
) : DreamPacket {
    override fun equals(other: Any?): Boolean =
        other is ServerAudioChunk &&
            id == other.id &&
            sessionId == other.sessionId &&
            timestampMs == other.timestampMs &&
            audioData.contentEquals(other.audioData)

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + timestampMs.hashCode()
        result = 31 * result + audioData.contentHashCode()
        return result
    }
}

/** Server -> client notification that the host-decoded stream session stopped or errored. */
@Serializable
data class ServerStreamStop(
    @ProtoNumber(1) val id: @Serializable(UuidSerializer::class) UUID = ZERO_UUID,
    @ProtoNumber(2) val sessionId: Long = 0L,
    @ProtoNumber(3) val reason: String = "",
) : DreamPacket
