package io.github.gycrosskit.wechat

/** 微信好友会话或朋友圈。 */
enum class WechatScene { SESSION, TIMELINE }
/** SDK 明确归属、本地单笔候选或无证据；SINGLE_PENDING 不能当作 VERIFIED。 */
enum class WechatAttribution { VERIFIED, SINGLE_PENDING, UNATTRIBUTED }

/** 提交状态；REQUESTED 只表示 SDK 受理。BUSY 保留兼容同 ID 重复持有，不作为跨类型互斥。 */
enum class WechatStatus { REQUESTED, BUSY, NOT_INSTALLED, UNSUPPORTED, INVALID_CONTENT, FAILED, CANCELLED }
