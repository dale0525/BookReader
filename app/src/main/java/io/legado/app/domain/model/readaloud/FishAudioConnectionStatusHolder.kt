package io.legado.app.domain.model.readaloud

import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class FishAudioConnectionState {
    Verified,
    AuthError,
    OtherError,
}

/** Fish Audio 最近一次连接测试结果的内存态：只存指纹，绝不存明文 API Key。 */
data class FishAudioConnectionRecord(
    val engineId: String?,
    val fingerprint: String,
    val state: FishAudioConnectionState,
    val updatedAt: Long,
)

/**
 * Fish Audio 连接测试结果持有者（进程内状态，不落库）。
 *
 * 供「AI 朗读准备度」只读观察：最近一次测试明确为 401/403 密钥错误且当前配置指纹仍一致时，
 * 准备度同步显示异常态；修改 API Key / 模型 / 地址后指纹不匹配，自动回到常规待验证态。
 */
object FishAudioConnectionStatusHolder {
    private val _status = MutableStateFlow<FishAudioConnectionRecord?>(null)
    val status: StateFlow<FishAudioConnectionRecord?> = _status.asStateFlow()

    fun record(
        engineId: String?,
        apiKey: String,
        model: String,
        baseUrl: String,
        state: FishAudioConnectionState,
        now: Long = System.currentTimeMillis(),
    ) {
        if (apiKey.isBlank()) {
            _status.value = null
            return
        }
        _status.value = FishAudioConnectionRecord(
            engineId = engineId,
            fingerprint = configFingerprint(apiKey, model, baseUrl),
            state = state,
            updatedAt = now,
        )
    }

    fun clear() {
        _status.value = null
    }

    fun configFingerprint(apiKey: String, model: String, baseUrl: String): String {
        val payload = "${apiKey.trim()}\n${model.trim()}\n${baseUrl.trim()}"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }
}

fun FishAudioConnectionRecord.matches(engine: CloudTtsEngine): Boolean =
    engineId == engine.id &&
        fingerprint == FishAudioConnectionStatusHolder.configFingerprint(
            engine.apiKey,
            engine.model,
            engine.baseUrl,
        )
