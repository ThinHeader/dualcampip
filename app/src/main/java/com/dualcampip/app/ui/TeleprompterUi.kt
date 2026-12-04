package com.dualcampip.app.ui

/** Teleprompter state that is shown in the preview but never burned into the MP4. */
data class TeleprompterUi(
    val enabled: Boolean = false,
    val phase: TeleprompterPhase = TeleprompterPhase.Off,
    val script: String = "",
    val heard: String = "",
    /** Index of the token the reader should be saying now. */
    val cursor: Int = 0,
    val tokenCount: Int = 0,
    val score: Float = 0f,
    val message: String? = null,
)

enum class TeleprompterPhase {
    Off,
    Loading,
    Running,
    Error,
}
