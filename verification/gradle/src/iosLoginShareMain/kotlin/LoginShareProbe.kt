import io.github.gycrosskit.wechat.*
import io.github.gycrosskit.wechat.kuikly.WechatModule

/** 只编译公开 API，测试不启动微信。 */
suspend fun loginShareProbe(listener: WechatListener) {
    val module = WechatModule()
    module.attach(listener)
    module.awaitSubmission("auth", WechatKind.AUTHORIZATION) { authorize("auth") }
    module.shareImageBase64("image", "AQ==", WechatScene.SESSION)
    module.shareWebPage("link", "https://example.com", "title", "", byteArrayOf(1), WechatScene.TIMELINE)
    module.cancel("auth")
    module.dispose()
}
