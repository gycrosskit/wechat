package io.github.gycrosskit.wechat.kuikly

import com.tencent.kuikly.core.nvi.serialization.json.JSONObject
import io.github.gycrosskit.wechat.*

/** 每个 Renderer 独立注册，销毁时调用 dispose。 */
class WechatModule : WechatModuleBase() {
    companion object {
        const val NAME = "GycWechat"
    }

    suspend fun awaitSubmission(requestId: String, kind: WechatKind, send: WechatModule.() -> Unit): WechatStatus =
        awaitRequest(requestId, kind) { send() }

    /** 暴露真实平台归属能力，宿主无需再次判断 Android/iOS/OHOS。 */
    val supportsTransferReceiptOwnership: Boolean get() = supportsMerchantTransferReceiptOwnership
    /** Set before attach to opt in to diagnostics on this Renderer. */
    var transferDiagnostics: ((WechatTransferDiagnosticEvent) -> Unit)? = null

    override fun configureListener(options: JSONObject) {
        if (transferDiagnostics != null) options.put("transferDiagnostics", true)
    }

    override fun clearListener() {
        transferDiagnostics = null
    }

    override fun parseReceipt(payload: JSONObject): WechatReceipt? {
        if (payload.optString("event") == "transfer_diagnostic") {
            payload.transferDiagnostic()?.let { transferDiagnostics?.invoke(it) }
            return null
        }
        return payload.receipt(when (payload.optString("kind")) {
            "authorization" -> WechatKind.AUTHORIZATION
            "share" -> WechatKind.SHARE
            "merchant_transfer" -> WechatKind.MERCHANT_TRANSFER
            else -> return null
        })
    }

    override fun openMerchantTransfer(requestId: String, merchantId: String, appId: String, packageValue: String) =
        call(requestId, "transfer", JSONObject().apply { put("merchantId", merchantId); put("appId", appId); put("packageValue", packageValue) })
}

private fun JSONObject.receipt(kind: WechatKind): WechatReceipt {
    val id = optString("requestId").takeIf(String::isNotBlank)
    return WechatReceipt(
        requestId = id,
        kind = kind,
        errorCode = optInt("errorCode"),
        authorizationCode = optString("authorizationCode").takeIf(String::isNotBlank),
        pageResult = optString("pageResult").takeIf(String::isNotBlank),
        candidateRequestId = optString("candidateRequestId").takeIf(String::isNotBlank),
        attribution = attribution(id),
    )
}

/** Sanitized native observation. Callback attribution never creates business receipt ownership. */
data class WechatTransferDiagnosticEvent(
    val platform: String,
    val stage: String,
    val status: String,
    val reason: String?,
    val elapsedMs: Long?,
    val requestId: String?,
    val sdkAccepted: Boolean?,
    val checkArgsPassed: Boolean?,
    val supportApi: Int?,
    val installed: Boolean?,
    val supported: Boolean?,
    val errorCode: Int?,
    val pageResult: String?,
    val attribution: WechatAttribution?,
    val callbackHandled: Boolean?,
    val callbackSource: String?,
    val pagePayloadState: WechatTransferPagePayloadState? = null,
)

private fun JSONObject.transferDiagnostic(): WechatTransferDiagnosticEvent? {
    val platform = optString("platform").takeIf { it in setOf("android", "ios", "ohos") } ?: return null
    val stage = optString("stage")
    val accepted = optionalBoolean("sdkAccepted")
    val handled = optionalBoolean("callbackHandled")
    val page = optString("pageResult").takeIf { it in setOf("success", "fail", "cancel") }
    val code = opt("errorCode")?.toString()?.toIntOrNull()
    val status = when (stage) {
        "preflight" -> if (optString("reason").isBlank()) "passed" else "failed"
        "submission" -> if (accepted == true) "requested" else "failed"
        "callback" -> when (WechatTransferPageStatus.from(code ?: 0, page)) {
            WechatTransferPageStatus.SUCCESS -> "success"
            WechatTransferPageStatus.FAILED -> "fail"
            WechatTransferPageStatus.CANCELLED -> "cancel"
            WechatTransferPageStatus.UNKNOWN -> "unknown"
        }
        "callback_handled" -> when (handled) { true -> "handled"; false -> "rejected"; null -> "unknown" }
        else -> return null
    }
    val id = optString("requestId").takeIf { it.isNotBlank() && it.length <= 128 }
    val attribution = if (stage != "callback") null
        else if (platform != "ios" && optionalBoolean("transactionMatched") == true && id != null) WechatAttribution.VERIFIED
        else WechatAttribution.UNATTRIBUTED
    val reason = optString("reason").takeIf { it in setOf(
        "invalid_request", "not_installed", "unsupported", "registration_failed", "request_check_failed",
        "send_rejected", "sdk_exception", "callback_duplicate", "callback_rejected", "unmatched_transaction",
        "pending_state", "transaction_collision",
    ) } ?: if (stage == "callback" && platform != "ios" && attribution == WechatAttribution.UNATTRIBUTED)
        "unmatched_transaction" else null
    return WechatTransferDiagnosticEvent(
        platform, stage, status, reason, opt("elapsedMs")?.toString()?.toLongOrNull()?.takeIf { it >= 0 },
        id.takeUnless { attribution == WechatAttribution.UNATTRIBUTED || stage == "callback_handled" },
        accepted, optionalBoolean("checkArgsPassed"), opt("supportApi")?.toString()?.toIntOrNull(),
        optionalBoolean("installed"), optionalBoolean("supported"), code, page, attribution, handled,
        optString("callbackSource").takeIf { it == "open_url" || it == "universal_link" },
        if (stage == "callback") WechatTransferPagePayloadState.entries.firstOrNull { it.name == optString("pagePayloadState") } else null,
    )
}

private fun JSONObject.optionalBoolean(key: String): Boolean? = opt(key)?.toString()?.toBooleanStrictOrNull()
