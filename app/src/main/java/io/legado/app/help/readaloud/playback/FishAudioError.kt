package io.legado.app.help.readaloud.playback

/**
 * Fish Audio（S3-Pro）强类型错误。
 *
 * 分类依据：HTTP 状态码 + `x-fish-error-code` / JSON `code` / `reason`。
 * 异常消息只包含固定错误类别名、数字 HTTP 状态码和固定提示，**绝不** 回显任何
 * 响应头/响应体原文（代理回显可能带出 API Key 或用户书本正文）。
 */
internal enum class FishAudioErrorKind {
    InvalidApiKey,
    InsufficientBalance,
    PermissionDenied,
    BadRequest,
    RateLimited,
    ServiceUnavailable,
    Network,
    Unknown;

    val retryable: Boolean
        get() = this == RateLimited || this == ServiceUnavailable || this == Network
}

internal class FishAudioException(
    val kind: FishAudioErrorKind,
    override val message: String,
) : Exception(message)

internal object FishAudioError {

    /**
     * 冲突优先级：HTTP 状态码（401/402/403/400/422/429/5xx）> `x-fish-error-code` > JSON `code` > `reason`。
     * 未知 code 时继续尝试 `reason`；仍未知则固定归类为 [FishAudioErrorKind.Unknown]。
     */
    fun classify(
        httpStatus: Int,
        fishCode: String? = null,
        jsonCode: String? = null,
        reason: String? = null,
    ): FishAudioException {
        val kind = when {
            httpStatus == 401 -> FishAudioErrorKind.InvalidApiKey
            httpStatus == 402 -> FishAudioErrorKind.InsufficientBalance
            httpStatus == 403 -> FishAudioErrorKind.PermissionDenied
            httpStatus == 400 || httpStatus == 422 -> FishAudioErrorKind.BadRequest
            httpStatus == 429 -> FishAudioErrorKind.RateLimited
            httpStatus in 500..599 -> FishAudioErrorKind.ServiceUnavailable
            else -> kindFromCode(fishCode)
                ?: kindFromCode(jsonCode)
                ?: kindFromCode(reason)
                ?: FishAudioErrorKind.Unknown
        }
        return FishAudioException(kind, userMessage(kind, httpStatus))
    }

    fun network(): FishAudioException =
        FishAudioException(FishAudioErrorKind.Network, userMessage(FishAudioErrorKind.Network, 0))

    private fun kindFromCode(code: String?): FishAudioErrorKind? {
        val normalized = code?.trim()?.lowercase().orEmpty()
        if (normalized.isEmpty()) return null
        return when {
            normalized.contains("invalid_api_key") ||
                normalized.contains("unauthorized") ||
                normalized.contains("authentication") -> FishAudioErrorKind.InvalidApiKey

            normalized.contains("insufficient") ||
                normalized.contains("balance") ||
                normalized.contains("quota") -> FishAudioErrorKind.InsufficientBalance

            normalized.contains("permission") ||
                normalized.contains("forbidden") -> FishAudioErrorKind.PermissionDenied

            normalized.contains("invalid_request") ||
                normalized.contains("bad_request") ||
                normalized.contains("validation") ||
                normalized.contains("text") -> FishAudioErrorKind.BadRequest

            normalized.contains("rate_limit") ||
                normalized.contains("too_many") ||
                normalized.contains("concurrency") -> FishAudioErrorKind.RateLimited

            normalized.contains("unavailable") ||
                normalized.contains("overload") ||
                normalized.contains("timeout") -> FishAudioErrorKind.ServiceUnavailable

            else -> null
        }
    }

    private fun userMessage(kind: FishAudioErrorKind, httpStatus: Int): String =
        when (kind) {
            FishAudioErrorKind.InvalidApiKey ->
                "Fish Audio 请求失败（InvalidApiKey，HTTP $httpStatus）：密钥无效，" +
                    "请到 Fish Audio 配置页检查 API Key 是否填写正确。"

            FishAudioErrorKind.InsufficientBalance ->
                "Fish Audio 请求失败（InsufficientBalance，HTTP $httpStatus）：余额不足，" +
                    "请检查账户余额；如果本来想用免费额度，请确认模型没有被误切换成付费的 s3-pro。"

            FishAudioErrorKind.PermissionDenied ->
                "Fish Audio 请求失败（PermissionDenied，HTTP $httpStatus）：权限不足，" +
                    "当前 API Key 没有调用该模型或音色的权限。"

            FishAudioErrorKind.BadRequest ->
                "Fish Audio 请求失败（BadRequest，HTTP $httpStatus）：请求或文本异常，" +
                    "请检查这一句是否为空白或只有标点，稍后重试。"

            FishAudioErrorKind.RateLimited ->
                "Fish Audio 请求失败（RateLimited，HTTP $httpStatus）：并发超限，" +
                    "免费层最多 5 路并发，客户端已自动退避重试，请稍候。"

            FishAudioErrorKind.ServiceUnavailable ->
                "Fish Audio 请求失败（ServiceUnavailable，HTTP $httpStatus）：服务暂时不可用，请稍后重试。"

            FishAudioErrorKind.Network ->
                "Fish Audio 请求失败（Network）：无法连接服务，请检查网络后重试。"

            FishAudioErrorKind.Unknown ->
                "Fish Audio 请求失败（Unknown，HTTP $httpStatus）：服务返回未知错误，请稍后重试或检查配置。"
        }
}
