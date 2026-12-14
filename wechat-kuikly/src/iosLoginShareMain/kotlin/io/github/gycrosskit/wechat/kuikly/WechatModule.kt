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

    override fun parseReceipt(payload: JSONObject): WechatReceipt? = when (payload.optString("kind")) {
        "authorization" -> payload.receipt(WechatKind.AUTHORIZATION)
        "share" -> payload.receipt(WechatKind.SHARE)
        else -> null
    }
}

private fun JSONObject.receipt(kind: WechatKind): WechatReceipt {
    val id = optString("requestId").takeIf(String::isNotBlank)
    return WechatReceipt(
        requestId = id,
        kind = kind,
        errorCode = optInt("errorCode"),
        authorizationCode = optString("authorizationCode").takeIf(String::isNotBlank),
        candidateRequestId = optString("candidateRequestId").takeIf(String::isNotBlank),
        attribution = attribution(id),
    )
}
