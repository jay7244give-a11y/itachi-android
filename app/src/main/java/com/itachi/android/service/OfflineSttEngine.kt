package com.itachi.android.service

/**
 * Selectable Speech-to-Text engine providers in ITACHI Android.
 */
enum class SttProviderType(val id: String, val label: String) {
    AUTO("auto", "自動優先"),
    SHERPA_ONNX("sherpa_onnx", "Sherpa-ONNX 串流中文"),
    VOSK("vosk", "Vosk 離線中文"),
    SYSTEM("system", "系統原生語音");

    companion object {
        fun fromId(raw: String?): SttProviderType {
            val clean = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.id == clean } ?: AUTO
        }
    }
}

/**
 * Common abstraction implemented by on-device offline STT engines (Sherpa-ONNX, Vosk).
 */
interface OfflineSttEngine {
    val providerType: SttProviderType
    fun isModelReady(): Boolean
    fun startListening(
        onPartial: (String) -> Unit,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    )
    fun stopListening()
    fun release()
}
