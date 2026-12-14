package io.github.gycrosskit.wechat

/** 对应 iOS 登录分享 Pod 的两种业务回执。 */
enum class WechatKind { AUTHORIZATION, SHARE }

data class WechatReceipt(
    val requestId: String?,
    val kind: WechatKind,
    val errorCode: Int,
    val authorizationCode: String? = null,
    val candidateRequestId: String? = null,
    val attribution: WechatAttribution = if (requestId != null) WechatAttribution.VERIFIED else WechatAttribution.UNATTRIBUTED,
) {
    /** 允许投递的原请求或分享候选；不会把候选提升为 VERIFIED。 */
    val routingRequestId: String? get() = when (attribution) {
        WechatAttribution.VERIFIED -> requestId
        WechatAttribution.SINGLE_PENDING -> candidateRequestId.takeIf { kind == WechatKind.SHARE }
        WechatAttribution.UNATTRIBUTED -> null
    }?.takeIf(String::isNotBlank)
}

/** 提交状态与最终回执分开交付；Android/iOS 原生客户端在 Main，Kuikly Module 在页面线程调用。 */
interface WechatListener {
    /** SDK 受理、拒绝或取消的提交状态；REQUESTED 不是授权/分享成功。 */
    fun onSubmitted(requestId: String, status: WechatStatus)
    /** 按 receipt.attribution 处理最终回执；授权 code 是短期敏感字段。 */
    fun onReceipt(receipt: WechatReceipt)
}

/** 由宿主在页面线程调用，同一实例内的请求 ID 不可复用。 */
interface WechatClient {
    /** 请求 OAuth code；组件生成随机 state 并严格匹配回跳，宿主后端负责换票。 */
    fun authorize(requestId: String)
    /** 只交付提交结果，不等待最终分享回执。recipientId 为可信目标 openId；senderOpenId 为当前发送者 openId，非空目标不降级普通好友。 */
    fun shareImage(requestId: String, data: ByteArray, scene: WechatScene, recipientId: String? = null, senderOpenId: String? = null)
    /** 分享无凭据 HTTP(S) 页面；缩略图是编码图片，标题/描述按厂商字符与 UTF-8 字节限制截断。 */
    fun shareWebPage(requestId: String, url: String, title: String, description: String, thumbnail: ByteArray, scene: WechatScene)
    /** 结束本地等待，无法关闭已打开的微信页面。 */
    fun cancel(requestId: String)
}

interface IosWechatBridge : WechatClient
class IosWechatClient(private val bridge: IosWechatBridge) : WechatClient by bridge
