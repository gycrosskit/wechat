# 更新记录

## 1.1.7

- HarmonyOS HAR 候选（未发布）。最低兼容版本调整为 HarmonyOS 5.0.2（API 14），目标版本保持 API 22。

## Maven 1.1.6-login-share

- iOS KMP 为登录和分享提供独立版本，与原生 `native-1.1.6` 登录分享变体配套。Android、鸿蒙和普通数字版本沿用完整接口。

## iOS Git Pod 1.1.6

- iOS Git Pod 新增 `NativeLoginShare` 和 `KuiklyLoginShare`。两个变体保留完整版微信 OpenSDK 2.1.0、授权、分享和系统回跳，编译时排除组件的商家转账入口、回执和诊断。

## HAR 1.1.6

- 最低兼容版本调整为 HarmonyOS `6.0.0(20)`，生产 HAR 与独立消费者保持一致；target 保留 `6.0.2(22)`。
- 仅发布新的 HarmonyOS patch；Maven 与 iOS Native 沿用 `1.1.5`，业务实现、公开 API 和厂商 SDK 保持。
- 本轮处于发布准备；SDK、实际包内容、Registry 安装与 API 20 真机行为分别留证。

## 1.1.5

- Android、iOS、鸿蒙商家转账诊断增加可选页面载荷状态，区分缺失、解析失败、未知和已识别。
- 沿用原有交易归属和业务回执，iOS 无可信归属时仍为 `UNATTRIBUTED`。

## 1.1.4

- 三端 Kuikly 新增可选商家转账诊断，记录能力检查、SDK 提交、页面回执和归属。业务回执独立交付。
- Android 微信 SDK 升至 `6.8.40`，iOS 升至 `2.1.0`，鸿蒙保持 `1.0.23`。
- Android 与鸿蒙按 transaction 验证回执归属。iOS 页面回执保留 `UNATTRIBUTED`。

## 1.1.3（渠道统一候选，未发布）

- Maven、Git Pod/SPM、HAR 与私有 OHPM 使用同一版本；旧 Tag、制品与摘要保持不变。
- 生产实现和厂商 SDK 不变，Renderer 构建依赖固定为原有 `2.29.1`。
- `1.1.2` 的既有 Tag 不移动；新版本通过当前项目入口编译，再由新版 Jenkins release 发布。

## 1.1.2（Maven/Native 统一版本候选，未发布）

- Maven/Git Pod/SPM 补齐至 1.1.2；HAR/OHPM 沿用已发布 har-1.1.2，不重新构建或提交。
- Maven 生产实现与 1.1.0 相同；Native 与 native-1.1.1 相同，保留 iOS 排队回执取消、同 ID 复用隔离及 SPM 外部厂商框架接线合同。版本统一不升级微信 SDK，也不改变业务回执语义。
- 保留 dev 的 JDK21 构建配置；候选 SDK 编译、冻结摘要与公开消费另验，历史发行记录和标签不变。

## 1.1.2 （HAR 候选）

- 补齐包内当前版本更新记录，修复 OHPM 提交时缺少当前版本 CHANGELOG 的拒绝。
- 延续上一版组件能力及宿主可选的 Kuikly Renderer 范围；API、厂商依赖与生命周期行为不变。
- 使用新不可变 HAR 版本，不覆盖旧标签或制品；构建、公开消费、审核与 Registry 安装分别验收，当前尚未发布。

## Native 1.1.1 / HAR 1.1.1

- iOS 以请求 UUID 保护已排队回执的交付资格，取消、失效与相同请求 ID 复用不交付旧回执；未撤销的同 ID 请求仍返回 busy。
- Renderer Pod/HAR 范围由宿主选择；Maven 复用 `1.1.0`，不陪发。
- Native/HAR 状态以精确 Release/Registry 及消费收据为准；iOS 分享缺 SDK transaction 的边界保持，设备微信行为另行验收。

## 1.1.0（发布候选）

- 登录、分享与转账按类型各保留当前轮，修正同类替换、旧取消和迟到回调隔离。
- 下沉提交等待、Base64 图片入口及回执投影/归属能力；保留 iOS 转账无可靠归属与页面结果不等于到账的边界。
- Maven、Native Git Pod/SPM 与 HAR 配套更新；公开发布、消费和设备验收分别留证，不覆盖旧版本。

## 1.0.1 - 2026-10-25

- 为本轮最新 dev 配套候选使用新版本，保留既有 1.0.0 标签和制品摘要；源码验证、制品生产与公开消费重新执行，当前尚未发布。

## 1.0.0（未发布）

- Maven、iOS Pod 与 OHPM 统一版本为 1.0.0；同仓模块使用同版，Kuikly 配套保持 2.29.1。
- 本地源码/产物消费与设备、远程发布验收分别记录；不覆盖旧标签或修改历史发布字节。

## 0.1.10-rc.1 / HAR 0.1.9-rc.1（2026-10-23，发布候选）

- Android/OHOS 转账提交受理后释放发送槽，保留有界且不阻塞的精确回执关联；微信未登录返回后可再次拉起。iOS 原有转账提交即释放合同通过回归核对。
- OHOS 同 AppID 配置刷新实际调用方 context，每笔请求固定 context，保留唯一 SDK。
- 不保存业务领取状态；已受理转账不再占用持久 journal，跨进程状态由服务端核实。

## HAR 0.1.8-rc.1（2026-10-18）

- OHOS 修复 early receipt 与 owner 清理重入时序；独立候选标签 `har-0.1.8-rc.1`，Maven `0.1.9`、Git Pod / SPM `native-0.1.9` 保持不变。
- HAR 构建及公开 Release 精确消费由组件专用 Jenkins 入口分别执行；源码、checksum、公开消费、Registry 与设备业务分别记录，准备状态不表示已发布。

## 0.1.7（2026-10-08）

- Swift OAuth 参数按 UTF-16 限额验证；Swift/OHOS 监听回放在撤销或替换后停止，OHOS 实时监听快照避免重入重复投递。配套 native-0.1.6 / HAR 0.1.6；收窄 CI 到源码、轻量 main 与精确 Release 消费。

## 0.1.6（2026-10-08）

- iOS指定联系人图片请求；三端UTF16/UTF8截断合同；OHOS URL按UTF8限制10KiB；保留可信回执归属。
- 更新功能、测试覆盖与平台差异文档；设备业务验收范围保持明确。

## 未发布

- iOS 指定联系人图片分享使用现用 SDK 2.0.7 的正式场景和收件人字段，携带可信发送者 openID；移除未有真实兼容故障证据的全量 Unsupported。无效参数、普通分享、取消和迟回执门禁沿用既有合同。
- 生产分享方法/回执回归、真实官方 SDK 类型检查通过；指定收件人真机发送尚未验收。

## native-0.1.4（2026-10-05）

- GycWechatNative Pod内部版本0.1.4，source使用独立不可变native-0.1.4 Git标签；标签固定本版提交，旧标签不覆盖。
- Swift拒绝成功OAuth回包的nil/空/纯Unicode空白code，与Android/OHOS错误语义一致，合法code原文保留。
- Maven0.1.5/HAR0.1.4及原协议保留；本native标签不产生新Maven坐标。
- [完整12个生产文件审查与直接Swift回执回归](docs/完整源码审查.md)完成；真实WechatOpenSDK-XCFramework2.0.7全源码编译及UIKit App最终链接通过；真实远程 Git Pod/UIKit App 与 Swift Package/device 编译通过，详见[发布验收](docs/native-0.1.4发布验收.md)。
