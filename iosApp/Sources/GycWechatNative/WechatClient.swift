import Foundation
import CryptoKit
import ImageIO
import Security
import UIKit
import WechatOpenSDK

/// 微信好友会话或朋友圈。
public enum WechatScene { case session, timeline }
/// 明确 state 证明、单笔候选或无归属证据；候选不能作为证明。
public enum WechatAttribution { case verified, singlePending, unattributed }
/// 授权、分享或商家确认页。
public enum WechatKind {
    case authorization, share
    #if !GYC_WECHAT_LOGIN_SHARE_ONLY
    case merchantTransfer
    #endif
}
/// 厂商结果；授权 code 交给后端，确认页结果不表示资金到账。
public struct WechatReceipt {
    /// iOS 分享/转账 SDK 未提供 transaction，因此恒为 nil。
    public let requestID: String?
    /// 实际 SDK 回执类型。
    public let kind: WechatKind
    /// 厂商错误码；成功授权缺少 code 时为 -1。
    public let errorCode: Int32
    /// 敏感短期 OAuth code，其他结果为 nil，禁止日志和持久化。
    public let authorizationCode: String?
    /// 仅表示确认页 result，不能据此判定资金到账。
    public let pageResult: String?
    /// 分享本地单笔候选 ID，默认 nil；SDK 未证明其归属。
    public var candidateRequestID: String? = nil
    /// 默认无归属证据；授权按 state 匹配后为 verified。
    public var attribution: WechatAttribution = .unattributed
}

#if !GYC_WECHAT_LOGIN_SHARE_ONLY
/// 页面 result 的解析证据；不改变业务回执或证明资金到账。
public enum WechatTransferPagePayloadState: String { case missing = "MISSING", parseFailed = "PARSE_FAILED", unknown = "UNKNOWN", recognized = "RECOGNIZED" }

/// 转账诊断与业务回执独立。SDK 错误文本供现场排查，可能含敏感信息。
public struct WechatTransferDiagnostic {
    public let phase: String
    public let requestID: String?
    public let failureStage: String?
    public let sdkAccepted: Bool?
    public let errorCode: Int32?
    public let errorMessage: String?
    public let pageResult: String?
    /// iOS SDK 无转账 transaction；nil 表示无法验证归属。
    public let transactionMatched: Bool? = nil
    /// 系统入口的处理结果，适用于微信回跳链路且无业务归属。
    public let callbackHandled: Bool?
    public let callbackSource: String?
    public let installed: Bool?
    public let supported: Bool?
    /// 从提交到 SDK 返回的单调时钟耗时。
    public let elapsedMs: Int?
    public let pagePayloadState: WechatTransferPagePayloadState?

    init(phase: String, requestID: String? = nil, failureStage: String? = nil, sdkAccepted: Bool? = nil,
         errorCode: Int32? = nil, errorMessage: String? = nil, pageResult: String? = nil,
         callbackHandled: Bool? = nil, callbackSource: String? = nil,
         installed: Bool? = nil, supported: Bool? = nil, elapsedMs: Int? = nil,
         pagePayloadState: WechatTransferPagePayloadState? = nil) {
        self.phase = phase
        self.requestID = requestID
        self.failureStage = failureStage
        self.sdkAccepted = sdkAccepted
        self.errorCode = errorCode
        self.errorMessage = errorMessage
        self.pageResult = pageResult
        self.callbackHandled = callbackHandled
        self.callbackSource = callbackSource
        self.installed = installed
        self.supported = supported
        self.elapsedMs = elapsedMs
        self.pagePayloadState = pagePayloadState
    }
}

public typealias WechatTransferDiagnosticSink = (WechatTransferDiagnostic) -> Void
#endif

/// 宿主持有唯一实例；所有入口和回调在主线程。注册前由宿主决定隐私授权。
public final class WechatClient: NSObject, WXApiDelegate {
    #if !GYC_WECHAT_LOGIN_SHARE_ONLY
    /// 主线程可选观察者；提交和回执照常交付，无业务归属的系统入口会单独报告。
    public var transferDiagnostics: WechatTransferDiagnosticSink?
    #endif

    private let session: WechatSession
    private let submitted: (String, String) -> Void
    private struct ModuleListener {
        let owns: (String) -> Bool
        let submitted: (String, String) -> Void
        let receipt: (WechatReceipt) -> Void
        #if !GYC_WECHAT_LOGIN_SHARE_ONLY
        let transferDiagnosticSink: (() -> WechatTransferDiagnosticSink?)?
        #endif
    }
    private var moduleListeners: [UUID: ModuleListener] = [:]
    private var receipt: ((WechatReceipt) -> Void)?
    private var receipts: [WechatReceipt] = []
    private var listenerGeneration: UInt64 = 0
    private let registered: Bool
    private var callbackDigests = Set<String>()
    private var callbacks: [String: CallbackDelegate] = [:]
    // SDK 回调可异步；每笔代理关联摘要，Client 保活，弱闭包避免环，旧代理仅处理一次。
    private final class CallbackDelegate: NSObject, WXApiDelegate {
        let request: (BaseReq) -> Void
        var response: ((BaseResp) -> Void)?
        init(request: @escaping (BaseReq) -> Void, response: @escaping (BaseResp) -> Void) {
            self.request = request; self.response = response
        }
        func onReq(_ req: BaseReq) {
            precondition(Thread.isMainThread)
            guard response != nil else { return }
            response = nil; request(req)
        }
        func onResp(_ resp: BaseResp) {
            precondition(Thread.isMainThread)
            let completion = response; response = nil
            completion?(resp)
        }
    }
    /// Main 注册一次 SDK；宿主传入 appID、HTTPS universalLink 和可选可信 journal。
    public init(appID: String, universalLink: String,
                onSubmitted: @escaping (String, String) -> Void,
                onReceipt: ((WechatReceipt) -> Void)? = nil,
                store: WechatAuthorizationStore? = nil) {
        precondition(Thread.isMainThread)
        self.session = WechatSession(store: store)
        self.submitted = onSubmitted
        self.receipt = onReceipt
        let link = URLComponents(string: universalLink)
        self.registered = !appID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && link?.scheme == "https" && link?.host != nil && WXApi.registerApp(appID, universalLink: universalLink)
        super.init()
    }
    /// Main 附着回执监听并回放最多 64 笔暂存结果，暂存随后清除。
    public func attach(_ listener: @escaping (WechatReceipt) -> Void) {
        precondition(Thread.isMainThread)
        receipt = listener
        listenerGeneration &+= 1
        let generation = listenerGeneration
        // 回调可同步撤销或替换 owner；未交付项保留给后继注册。
        while listenerGeneration == generation && !receipts.isEmpty {
            listener(receipts.removeFirst())
        }
    }
    /// Main 撤销监听；在途等待保留，回执仍可暂存。
    public func detach() { precondition(Thread.isMainThread); listenerGeneration &+= 1; receipt = nil }
    private func deliver(_ result: WechatReceipt) {
        var deliveredToModule = false
        if let id = result.requestID ?? result.candidateRequestID {
            for (key, listener) in moduleListeners where moduleListeners[key] != nil && listener.owns(id) {
                deliveredToModule = true
                listener.receipt(result)
            }
        }
        if let receipt { receipt(result) } else if !deliveredToModule {
            // ponytail: 最多缓存 64 笔，跨进程结果交付由宿主保存。
            if receipts.count == 64 { receipts.removeFirst() }
            receipts.append(result)
        }
    }
    /// Main：按 Renderer 持有的 ID 过滤，不替换原宿主监听或重建 SDK client。
    @discardableResult public func addModuleListener(owns: @escaping (String) -> Bool,
        onSubmitted: @escaping (String, String) -> Void, onReceipt: @escaping (WechatReceipt) -> Void) -> UUID {
        #if GYC_WECHAT_LOGIN_SHARE_ONLY
        registerModuleListener(ModuleListener(owns: owns, submitted: onSubmitted, receipt: onReceipt))
        #else
        addModuleListener(owns: owns, onSubmitted: onSubmitted, onReceipt: onReceipt, transferDiagnosticSink: nil)
        #endif
    }
    #if !GYC_WECHAT_LOGIN_SHARE_ONLY
    /// Main：预先采集 Renderer 监听快照，提交回调释放 ID 后仍能发给原监听。
    @discardableResult public func addModuleListener(owns: @escaping (String) -> Bool,
        onSubmitted: @escaping (String, String) -> Void, onReceipt: @escaping (WechatReceipt) -> Void,
        transferDiagnosticSink: (() -> WechatTransferDiagnosticSink?)?) -> UUID {
        registerModuleListener(ModuleListener(owns: owns, submitted: onSubmitted, receipt: onReceipt,
                                              transferDiagnosticSink: transferDiagnosticSink))
    }
    #endif
    private func registerModuleListener(_ listener: ModuleListener) -> UUID {
        precondition(Thread.isMainThread)
        let id = UUID()
        moduleListeners[id] = listener
        var index = 0
        while moduleListeners[id] != nil && index < receipts.count {
            let value = receipts[index]
            if let requestID = value.requestID ?? value.candidateRequestID, listener.owns(requestID) {
                receipts.remove(at: index)
                listener.receipt(value)
            } else { index += 1 }
        }
        return id
    }
    #if !GYC_WECHAT_LOGIN_SHARE_ONLY
    private typealias TransferDiagnosticDestination = (UUID, WechatTransferDiagnosticSink)
    private func transferDiagnosticDestination(requestID: String?) -> TransferDiagnosticDestination? {
        // 回执无归属时只选择一个可用监听，避免每个 Renderer 重复报告。
        for (token, listener) in moduleListeners where requestID.map(listener.owns) ?? true {
            if let sink = listener.transferDiagnosticSink?() { return (token, sink) }
        }
        return nil
    }
    private func reportTransferDiagnostic(_ value: WechatTransferDiagnostic, finish: () -> Void = {}) {
        let destination = transferDiagnosticDestination(requestID: value.requestID)
        finish()
        deliverTransferDiagnostic(value, to: destination)
    }
    private func deliverTransferDiagnostic(_ value: WechatTransferDiagnostic, to destination: TransferDiagnosticDestination?) {
        transferDiagnostics?(value)
        if let (token, sink) = destination, moduleListeners[token] != nil { sink(value) }
    }
    #endif
    /// Main：只移除这个 Renderer 的监听。
    public func removeModuleListener(_ id: UUID) { precondition(Thread.isMainThread); moduleListeners.removeValue(forKey: id) }
    /// Main：true 仅表示可提供单笔分享候选；图片受理、已收到图片回执或已发送分享取消后恒为 false。
    public var canCorrelateShareReceipt: Bool {
        precondition(Thread.isMainThread)
        return session.canCorrelateShareReceipt
    }
    /// Main：查询提交/授权等待或本地分享候选，不代表 SDK 已证明分享成功。
    public func hasPendingRequest(requestID: String) -> Bool {
        precondition(Thread.isMainThread)
        return session.isCurrent(requestID)
    }
    /// Main：已有 Renderer 持有的 ID 不可由新 Renderer 重复提交或认领。
    public func hasModuleOwner(requestID: String) -> Bool {
        precondition(Thread.isMainThread)
        return moduleListeners.values.contains { $0.owns(requestID) }
    }
    /// Main：仅可信 OAuth pending/缓冲可恢复；已归属其他 Renderer 的请求不能再次认领。
    public func canResume(requestID: String) -> Bool {
        precondition(Thread.isMainThread)
        return !hasModuleOwner(requestID: requestID) &&
            (session.canResume(requestID) || receipts.contains { $0.requestID == requestID })
    }
    private func notifySubmitted(_ id: String, _ status: String) {
        for (key, listener) in moduleListeners where moduleListeners[key] != nil && listener.owns(id) { listener.submitted(id, status) }
        submitted(id, status)
    }
    /// Main 将 URL 交官方 SDK 验证；摘要去重但不保存包含 code 的原始 URL。
    public func handleOpenURL(_ url: URL) -> Bool {
        precondition(Thread.isMainThread)
        let source = "open_url"
        guard registered else { return reportCallback(source, handled: false, failureStage: "registration_failed") }
        return handleCallback(url, source: source) { WXApi.handleOpen(url, delegate: $0) }
    }
    /// Main 将 Universal Link 交官方 SDK 验证并摘要去重。
    public func handleUniversalLink(_ activity: NSUserActivity) -> Bool {
        precondition(Thread.isMainThread)
        let source = "universal_link"
        guard registered else { return reportCallback(source, handled: false, failureStage: "registration_failed") }
        guard let url = activity.webpageURL else { return reportCallback(source, handled: false, failureStage: "invalid_request") }
        return handleCallback(url, source: source) { WXApi.handleOpenUniversalLink(activity, delegate: $0) }
    }
    /// Main 开始 OAuth；生成安全随机 state 并严格匹配最终回执。
    public func authorize(requestID: String) {
        precondition(Thread.isMainThread)
        var random = [UInt8](repeating: 0, count: 32)
        guard SecRandomCopyBytes(kSecRandomDefault, random.count, &random) == errSecSuccess else { notifySubmitted(requestID, "failed"); return }
        let state = random.map { String(format: "%02x", $0) }.joined()
        guard begin(requestID, state: state) else { return }
        let request = SendAuthReq()
        request.scope = "snsapi_userinfo"
        request.state = state
        send(request, id: requestID)
    }
    /// Main 分享编码图片，最大 25 MiB；仅等待 SDK 受理，指定联系人使用同 App 的可信双方 openId。
    public func shareImage(requestID: String, data: Data, scene: WechatScene, recipientID: String? = nil, senderOpenID: String? = nil) {
        precondition(Thread.isMainThread)
        if let recipientID {
            guard !recipientID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, scene == .session else { notifySubmitted(requestID, "invalid_content"); return }
            guard senderOpenID?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false else { notifySubmitted(requestID, "unsupported"); return }
        }
        guard !data.isEmpty, data.count <= 25 * 1024 * 1024 else { notifySubmitted(requestID, "invalid_content"); return }
        guard begin(requestID, sharing: .submissionOnly) else { return }
        guard let thumb = Self.thumbnail(data) else { reject(requestID, "invalid_content"); return }
        let image = WXImageObject()
        image.imageData = data
        let message = WXMediaMessage()
        message.mediaObject = image
        message.thumbData = thumb
        share(message, id: requestID, scene: scene, recipientID: recipientID, senderOpenID: senderOpenID)
    }
    /// Main 分享无凭据 HTTP(S) 页面；标题/描述限制同时按字符和 UTF-8 字节截断。
    public func shareWebPage(requestID: String, url: String, title: String, description: String, thumbnail: Data, scene: WechatScene) {
        precondition(Thread.isMainThread)
        let address = URLComponents(string: url)
        guard ["http", "https"].contains(address?.scheme?.lowercased() ?? ""), address?.host?.isEmpty == false, address?.user == nil, address?.password == nil,
              url.utf8.count <= 10 * 1024, !thumbnail.isEmpty, thumbnail.count <= 25 * 1024 * 1024 else { notifySubmitted(requestID, "invalid_content"); return }
        guard begin(requestID, sharing: .tracked) else { return }
        guard let thumb = Self.thumbnail(thumbnail) else { reject(requestID, "invalid_content"); return }
        let webpage = WXWebpageObject()
        webpage.webpageUrl = url
        let message = WXMediaMessage()
        message.mediaObject = webpage
        message.title = wechatText(title, characters: 256, bytes: 512)
        message.description = wechatText(description, characters: 512, bytes: 1024)
        message.thumbData = thumb
        share(message, id: requestID, scene: scene)
    }
    #if !GYC_WECHAT_LOGIN_SHARE_ONLY
    /// Main 打开商家转账确认页，参数原样 URL 编码；确认回执不表示到账。
    public func openMerchantTransfer(requestID: String, merchantID: String, appID: String, packageValue: String) {
        precondition(Thread.isMainThread)
        guard [merchantID, appID, packageValue].allSatisfy({ !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }),
              let merchant = Self.encode(merchantID), let app = Self.encode(appID), let package = Self.encode(packageValue) else {
            reportTransferDiagnostic(.init(phase: "preflight", requestID: requestID, failureStage: "invalid_request")) {
                notifySubmitted(requestID, "invalid_content")
            }
            return
        }
        guard begin(requestID) else { return }
        let request = WXOpenBusinessViewReq()
        request.businessType = "requestMerchantTransfer"
        request.query = "mchId=\(merchant)&appId=\(app)&package=\(package)"
        send(request, id: requestID)
    }
    #endif
    /// Main 清除本地等待，不能关闭微信；已发送分享取消后，后续分享回执不再提供候选归属。
    public func cancel(requestID: String) { _ = cancelWithResult(requestID: requestID) }
    /// Main：false 表示未知或可信 journal 清除失败，保留原等待，允许重试。
    @discardableResult public func cancelWithResult(requestID: String) -> Bool {
        precondition(Thread.isMainThread)
        receipts.removeAll { $0.requestID == requestID || $0.candidateRequestID == requestID }
        let cancelled = session.cancel(requestID)
        if cancelled { notifySubmitted(requestID, "cancelled") }
        return cancelled
    }
    public func onReq(_ req: BaseReq) {}
    public func onResp(_ resp: BaseResp) { onResp(resp, callbackDigest: nil) }
    private func onResp(_ resp: BaseResp, callbackDigest: String?, callbackSource: String? = nil) {
        precondition(Thread.isMainThread)
        if let auth = resp as? SendAuthResp {
            let submitting = session.submittingAuthorization(auth.state)
            guard let id = session.consumeAuthorization(auth.state) else { finishCallback(callbackDigest, handled: false); return }
            finishCallback(callbackDigest, handled: true)
            let code = auth.errCode == 0 ? auth.code.flatMap { $0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? nil : $0 } : nil
            deliver(WechatReceipt(requestID: id, kind: .authorization, errorCode: auth.errCode == 0 && code == nil ? -1 : auth.errCode, authorizationCode: code, pageResult: nil, attribution: .verified))
            if submitting { notifySubmitted(id, "requested") }
            return
        }
        if resp is SendMessageToWXResp {
            finishCallback(callbackDigest, handled: true)
            let submitting = session.submittingShare
            let candidate = session.consumeShare()
            deliver(WechatReceipt(requestID: nil, kind: .share, errorCode: resp.errCode, authorizationCode: nil, pageResult: nil, candidateRequestID: candidate, attribution: candidate == nil ? .unattributed : .singlePending))
            if let candidate, submitting { notifySubmitted(candidate, "requested") }
            return
        }
        #if !GYC_WECHAT_LOGIN_SHARE_ONLY
        if let transfer = resp as? WXOpenBusinessViewResp, transfer.businessType == "requestMerchantTransfer" {
            finishCallback(callbackDigest, handled: true)
            let data = transfer.extMsg?.data(using: .utf8)
            let json = data.flatMap { try? JSONSerialization.jsonObject(with: $0) } as? [String: Any]
            let pageResult = json?["result"] as? String
            let pagePayloadState: WechatTransferPagePayloadState
            if transfer.extMsg == nil { pagePayloadState = .missing }
            else if json == nil { pagePayloadState = .parseFailed }
            else if json?["result"] == nil { pagePayloadState = .missing }
            else if let pageResult, ["success", "fail", "cancel"].contains(pageResult) { pagePayloadState = .recognized }
            else { pagePayloadState = .unknown }
            let diagnosticPageResult = pageResult.flatMap { ["success", "fail", "cancel"].contains($0) ? $0 : nil }
            let errorCode = resp.errCode
            let errorMessage = resp.errStr
            reportTransferDiagnostic(.init(phase: "callback", errorCode: errorCode, errorMessage: errorMessage,
                                           pageResult: diagnosticPageResult, callbackSource: callbackSource, pagePayloadState: pagePayloadState)) {
                deliver(WechatReceipt(requestID: nil, kind: .merchantTransfer, errorCode: errorCode, authorizationCode: nil, pageResult: pageResult))
            }
            return
        }
        #endif
        finishCallback(callbackDigest, handled: true)
    }
    private func finishCallback(_ digest: String?, handled: Bool) {
        guard let digest else { return }
        callbacks.removeValue(forKey: digest)
        if handled { callbackDigests.insert(digest) }
    }
    private func begin(_ id: String, state: String? = nil, sharing: WechatSession.ShareMode? = nil) -> Bool {
        func rejectPreflight(_ status: String, _ stage: String, installed: Bool? = nil, supported: Bool? = nil) -> Bool {
            #if !GYC_WECHAT_LOGIN_SHARE_ONLY
            if state == nil && sharing == nil {
                reportTransferDiagnostic(.init(phase: "preflight", requestID: id, failureStage: stage,
                                               installed: installed, supported: supported)) { notifySubmitted(id, status) }
                return false
            }
            #endif
            notifySubmitted(id, status)
            return false
        }
        guard registered else { return rejectPreflight("failed", "registration_failed") }
        guard WXApi.isWXAppInstalled() else { return rejectPreflight("not_installed", "not_installed", installed: false) }
        guard WXApi.isWXAppSupport() else { return rejectPreflight("unsupported", "unsupported", installed: true, supported: false) }
        if let status = session.begin(id, state: state, sharing: sharing, onReplaced: { self.notifySubmitted($0, "cancelled") }) {
            return rejectPreflight(status, "invalid_request", installed: true, supported: true)
        }
        return session.isSubmitting(id)
    }
    private func reject(_ id: String, _ status: String) { _ = session.cancel(id); notifySubmitted(id, status) }
    private func share(_ message: WXMediaMessage, id: String, scene: WechatScene, recipientID: String? = nil, senderOpenID: String? = nil) {
        let request = SendMessageToWXReq()
        request.bText = false
        request.message = message
        request.scene = scene == .timeline ? Int32(WXSceneTimeline.rawValue) : Int32(WXSceneSession.rawValue)
        if let recipientID {
            request.scene = Int32(WXSceneSpecifiedSession.rawValue)
            request.toUserOpenId = recipientID
            request.openID = senderOpenID ?? ""
        }
        send(request, id: id)
    }
    private func send(_ request: BaseReq, id: String) {
        guard session.isSubmitting(id) else { return }
        if request is SendMessageToWXReq, !session.dispatchedShare(id) { return }
        #if !GYC_WECHAT_LOGIN_SHARE_ONLY
        let isTransfer = (request as? WXOpenBusinessViewReq)?.businessType == "requestMerchantTransfer"
        // 业务取消会释放 ID，但仍需把迟到的 SDK 结果交给原监听诊断。
        let destination = isTransfer ? transferDiagnosticDestination(requestID: id) : nil
        let started = isTransfer ? DispatchTime.now() : nil
        #endif
        WXApi.send(request) { [weak self] accepted in
            #if !GYC_WECHAT_LOGIN_SHARE_ONLY
            let elapsedMs = started.map { Int((DispatchTime.now().uptimeNanoseconds - $0.uptimeNanoseconds) / 1_000_000) }
            #endif
            DispatchQueue.main.async {
                guard let self else { return }
                if self.session.submitted(id, accepted: accepted) {
                    self.notifySubmitted(id, accepted ? "requested" : "failed")
                }
                #if !GYC_WECHAT_LOGIN_SHARE_ONLY
                if let elapsedMs {
                    self.deliverTransferDiagnostic(.init(phase: "submission", requestID: id,
                        failureStage: accepted ? nil : "send_rejected", sdkAccepted: accepted,
                        installed: true, supported: true, elapsedMs: elapsedMs), to: destination)
                }
                #endif
            }
        }
    }
    private func reportCallback(_ source: String, handled: Bool, failureStage: String? = nil) -> Bool {
        #if !GYC_WECHAT_LOGIN_SHARE_ONLY
        reportTransferDiagnostic(.init(phase: "callback_handled", failureStage: failureStage,
                                       callbackHandled: handled, callbackSource: source))
        #endif
        return handled
    }
    private func handleCallback(_ url: URL, source: String, handle: (WXApiDelegate) -> Bool) -> Bool {
        // 只存摘要，不保留包含 OAuth code 或支付参数的原始 URL。
        let digest = SHA256.hash(data: Data(url.absoluteString.utf8)).map { String(format: "%02x", $0) }.joined()
        guard !callbackDigests.contains(digest), callbacks[digest] == nil else {
            return reportCallback(source, handled: false, failureStage: "callback_duplicate")
        }
        let callback = CallbackDelegate(request: { [weak self] in
            self?.finishCallback(digest, handled: true); self?.onReq($0)
        },
            response: { [weak self] in self?.onResp($0, callbackDigest: digest, callbackSource: source) })
        callbacks[digest] = callback
        let accepted = handle(callback)
        if !accepted {
            callback.response = nil
            // 同步回调可在交付时重入；旧 SDK 返回值不能撤销新代理。
            if callbacks[digest] === callback { callbacks.removeValue(forKey: digest) }
        }
        return reportCallback(source, handled: accepted, failureStage: accepted ? nil : "callback_rejected")
    }
    #if !GYC_WECHAT_LOGIN_SHARE_ONLY
    private static func encode(_ value: String) -> String? {
        value.addingPercentEncoding(withAllowedCharacters: CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"))
    }
    #endif
    private static func thumbnail(_ data: Data) -> Data? {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true, kCGImageSourceThumbnailMaxPixelSize: 160] as CFDictionary) else { return nil }
        let bitmap = UIImage(cgImage: image)
        for quality in stride(from: 0.8, through: 0.1, by: -0.1) {
            if let bytes = bitmap.jpegData(compressionQuality: quality), bytes.count <= 32 * 1024 { return bytes }
        }
        return nil
    }
}
