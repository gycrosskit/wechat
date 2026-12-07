package io.github.gycrosskit.wechat

/** 商家转账排障快照。`errorMessage` 仅供受信本地诊断，可能包含厂商敏感信息。 */
data class WechatTransferDiagnostic(
    val phase: String,
    val requestId: String? = null,
    val failureStage: String? = null,
    val sdkAccepted: Boolean? = null,
    val supportApi: Int? = null,
    val errorCode: Int? = null,
    val errorMessage: String? = null,
    val pageResult: String? = null,
    val transactionMatched: Boolean? = null,
    val callbackHandled: Boolean? = null,
    val exceptionType: String? = null,
    val checkArgsPassed: Boolean? = null,
    val elapsedMs: Long? = null,
    val pagePayloadState: WechatTransferPagePayloadState? = null,
)
