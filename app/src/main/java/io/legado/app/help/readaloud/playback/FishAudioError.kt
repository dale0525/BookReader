package io.legado.app.help.readaloud.playback

/**
 * Fish Audio（S3-Pro）强类型错误。
 *
 * 分类依据：`x-fish-error-code` / JSON 里的 `code`、`reason` 加上 HTTP 状态码。
 * 提示一律用大白话，且 **绝不** 打印明文 API Key 或用户书本正文（响应体里可能回显输入，
 * 所以这里只引用错误码，不回填原始 detail）。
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

    fun classify(
        httpStatus: Int,
        fishCode: String? = null,
        reason: String? = null,
    ): FishAudioException {
        val kind = when {
            httpStatus == 401 -> FishAudioErrorKind.InvalidApiKey
            httpStatus == 402 -> FishAudioErrorKind.InsufficientBalance
            httpStatus == 403 -> FishAudioErrorKind.PermissionDenied
            httpStatus == 400 || httpStatus == 422 -> FishAudioErrorKind.BadRequest
            httpStatus == 429 -> FishAudioErrorKind.RateLimited
            httpStatus in 500..599 -> FishAudioErrorKind.ServiceUnavailable
            else -> kindFromCode(fishCode) ?: kindFromCode(reason) ?: FishAudioErrorKind.Unknown
        }
        return FishAudioException(kind, userMessage(kind, httpStatus, fishCode ?: reason))
    }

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

    private fun userMessage(
        kind: FishAudioErrorKind,
        httpStatus: Int,
        safeCode: String?,
    ): String = when (kind) {
        FishAudioErrorKind.InvalidApiKey ->
            "Fish Audio 密钥无效（401）：请到 Fish Audio 配置页检查 API Key 是否填写正确。"

        FishAudioErrorKind.InsufficientBalance ->
            "Fish Audio 余额不足（402）：请检查账户余额；如果本来想用免费额度，" +
                "请确认模型没有被误切换成付费的 s3-pro。"

        FishAudioErrorKind.PermissionDenied ->
            "Fish Audio 权限不足（403）：当前 API Key 没有调用该模型或音色的权限。"

        FishAudioErrorKind.BadRequest ->
            "Fish Audio 请求或文本异常（400）：请检查这一句是否为空白或只有标点，稍后重试。"

        FishAudioErrorKind.RateLimited ->
            "Fish Audio 并发超限（429）：免费层最多 5 路并发，客户端已自动退避重试，请稍候。"

        FishAudioErrorKind.ServiceUnavailable ->
            "Fish Audio 服务暂时不可用（HTTP $httpStatus）：请稍后重试。"

        FishAudioErrorKind.Network ->
            "无法连接 Fish Audio：请检查网络后重试。"

        FishAudioErrorKind.Unknown -> buildString {
            append("Fish Audio 请求失败（HTTP $httpStatus）")
            safeCode?.trim()?.takeIf(String::isNotEmpty)?.let { append("：$it") }
            append("，请稍后重试或检查配置。")
        }
    }
}
