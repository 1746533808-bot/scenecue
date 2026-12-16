package com.scenecue.domain.live

import kotlinx.coroutines.flow.Flow

/** Frame source used by G1 Live. G1 ships a video-file source; CameraX comes later. */
interface LiveFrameSource {
    /**
     * The collector is responsible for cancellation. Implementations must release any
     * MediaMetadataRetriever / MediaCodec resources when collection stops or is cancelled.
     */
    fun frames(): Flow<LiveFrame>
}

data class LiveFrame(
    val frameId: Long,
    val timestampMs: Long,
    val jpeg: ByteArray,
    val sourceWidth: Int? = null,
    val sourceHeight: Int? = null
)
