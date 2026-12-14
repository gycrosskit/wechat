import CoreFoundation
import Foundation
import UIKit
import OpenKuiklyIOSRender

/// 每 Renderer 一个 receiver，clientProvider 始终返回宿主既有进程 client；回跳仍交给该 client。
@objc(GycWechat)
public final class WechatModule: KRBaseModule {
    public static var clientProvider: (() -> WechatClient?)?
    private let lifecycleLock = NSLock()
    private var invalidated = false
    private var released = false
    private var client: WechatClient?
    private var registration: UUID?
    // Main-only 资源；失效页面的 reservation 保留到 Main 完成取消，避免新页面先认领后被旧清理取消。
    private final class OwnedRequests { var ids = Set<String>() }
    private let ownership = OwnedRequests()
    private var ids: Set<String> { get { ownership.ids } set { ownership.ids = newValue } }
    private var submissions: [String: (callback: KuiklyRenderCallback?, awaitsReceipt: Bool)] = [:]
    private var receivedBeforeSubmission = Set<String>()
    private var cancelling = Set<String>()
    private var listener: KuiklyRenderCallback?
    #if !GYC_WECHAT_LOGIN_SHARE_ONLY
    private var diagnosticToken: UUID?
    #endif
    private var bufferedAuthorization: WechatReceipt?
    private var queuedReceipts: [String: UUID] = [:]
    private var activationObserver: NSObjectProtocol?
    private var active: Bool { withState { !invalidated && !released } }

    // 锁只保护桥的资源归属；SDK/Renderer callback 不在锁内执行，避免跨线程同步通信死锁。
    private func withState<T>(_ body: () -> T) -> T {
        lifecycleLock.lock(); defer { lifecycleLock.unlock() }; return body()
    }
    private func nativeClient() -> WechatClient? {
        if let existing = withState({ client }) { return existing }
        let supplied = Self.clientProvider?()
        return withState {
            guard !invalidated, !released else { return nil }
            client = supplied
            return supplied
        }
    }
    public override class func moduleName() -> String { "GycWechat" }
    public override func hrv_call(withMethod method: String, params: Any?, callback: KuiklyRenderCallback?) -> Any? {
        onMain { [weak self] in self?.perform(method, params: params, callback: callback) }
        return nil
    }
    private func perform(_ method: String, params: Any?, callback: KuiklyRenderCallback?) {
        guard active else { return }
        guard let text = params as? String, let data = text.data(using: .utf8),
              let args = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { deliver(["status": "invalid_content"], callback: callback); return }
        guard let client = nativeClient() else { if active { deliver(["status": "unsupported"], callback: callback) }; return }
        if method == "listen" {
            #if !GYC_WECHAT_LOGIN_SHARE_ONLY
            let diagnostics = (args["transferDiagnostics"] as? NSNumber).map {
                CFGetTypeID($0) == CFBooleanGetTypeID() && $0.boolValue
            } ?? false
            #endif
            let restored = (args["restoredRequestId"] as? String).flatMap { client.canResume(requestID: $0) ? $0 : nil }
            let register = withState { () -> Bool in
                guard !invalidated, !released else { return false }
                listener = callback
                #if !GYC_WECHAT_LOGIN_SHARE_ONLY
                diagnosticToken = diagnostics && callback != nil ? UUID() : nil
                #endif
                if let restored { ids.insert(restored) }
                return registration == nil
            }
            if register {
                let owns: (String) -> Bool = { [ownership] in ownership.ids.contains($0) }
                let submitted: (String, String) -> Void = { [weak self] in self?.submitted($0, status: $1) }
                let receipt: (WechatReceipt) -> Void = { [weak self] in self?.receipt($0) }
                #if GYC_WECHAT_LOGIN_SHARE_ONLY
                let token = client.addModuleListener(owns: owns, onSubmitted: submitted, onReceipt: receipt)
                #else
                let token = client.addModuleListener(owns: owns, onSubmitted: submitted, onReceipt: receipt,
                    transferDiagnosticSink: { [weak self] in self?.transferDiagnosticSink() })
                #endif
                let retained = withState { () -> Bool in
                    guard !invalidated, !released else { return false }
                    registration = token
                    return true
                }
                if !retained { client.removeModuleListener(token) }
            }
            return
        }
        if method == "unlisten" { release(); return }
        guard withState({ listener != nil }), active else { if active { deliver(["status": "unsupported"], callback: callback) }; return }
        guard let id = args["requestId"] as? String, !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, id.utf16.count <= 128 else { deliver(["status": "invalid_content"], callback: callback); return }
        withState { ids = ids.filter { submissions[$0] != nil || bufferedAuthorization?.requestID == $0 || client.hasPendingRequest(requestID: $0) } }
        if method == "cancel" {
            let owned = withState { () -> Bool in
                guard !invalidated, !released, ids.contains(id) || queuedReceipts[id] != nil else { return false }
                cancelling.insert(id); return true
            }
            guard owned else { if active { deliver(["status": "no_pending"], callback: callback) }; return }
            let buffered = withState { bufferedAuthorization?.requestID == id }
            // 先按请求撤销排队资格，再调用 SDK，避免 Context 在取消期间抢先交付。
            let queued = withState { queuedReceipts.removeValue(forKey: id) != nil }
            let cancelled = client.cancelWithResult(requestID: id) || buffered || queued
            withState {
                cancelling.remove(id)
                if cancelled {
                    ids.remove(id); submissions.removeValue(forKey: id); receivedBeforeSubmission.remove(id)
                    if bufferedAuthorization?.requestID == id { bufferedAuthorization = nil }
                }
            }
            if cancelled && buffered {
                let observer = withState { () -> NSObjectProtocol? in
                    let token = activationObserver; activationObserver = nil; return token
                }
                if let observer { NotificationCenter.default.removeObserver(observer) }
            }
            if active { deliver(["status": cancelled ? "cancelled" : "no_pending"], callback: callback) }
            return
        }
        guard !client.hasModuleOwner(requestID: id), withState({ queuedReceipts[id] == nil }) else { deliver(["status": "busy"], callback: callback); return }
        #if GYC_WECHAT_LOGIN_SHARE_ONLY
        let methods = ["authorize", "image", "webpage"]
        #else
        let methods = ["authorize", "image", "webpage", "transfer"]
        #endif
        guard methods.contains(method) else { deliver(["status": "unsupported"], callback: callback); return }
        let awaitsReceipt = method != "image" && (method != "webpage" || client.canCorrelateShareReceipt)
        let retained = withState { () -> Bool in
            guard !invalidated, !released else { return false }
            ids.insert(id); submissions[id] = (callback, awaitsReceipt); return true
        }
        guard retained, active else { return }
        if method == "authorize" { client.authorize(requestID: id); return }
        #if !GYC_WECHAT_LOGIN_SHARE_ONLY
        if method == "transfer" {
            guard let merchant = args["merchantId"] as? String, let app = args["appId"] as? String, let package = args["packageValue"] as? String else { submitted(id, status: "invalid_content"); return }
            client.openMerchantTransfer(requestID: id, merchantID: merchant, appID: app, packageValue: package)
            return
        }
        #endif
        guard let sceneValue = args["scene"] as? String, ["session", "timeline"].contains(sceneValue),
              let encoded = args[method == "image" ? "data" : "thumbnail"] as? String,
              encoded.utf8.count <= 34_952_536, let bytes = Data(base64Encoded: encoded), !bytes.isEmpty, bytes.count <= 25 * 1024 * 1024 else { submitted(id, status: "invalid_content"); return }
        let scene: WechatScene = sceneValue == "timeline" ? .timeline : .session
        if method == "image" {
            for key in ["recipientId", "senderOpenId"] where args[key] != nil && !(args[key] is String) { submitted(id, status: "invalid_content"); return }
            client.shareImage(requestID: id, data: bytes, scene: scene, recipientID: args["recipientId"] as? String, senderOpenID: args["senderOpenId"] as? String)
        } else {
            guard let url = args["url"] as? String, let title = args["title"] as? String, let description = args["description"] as? String else { submitted(id, status: "invalid_content"); return }
            client.shareWebPage(requestID: id, url: url, title: title, description: description, thumbnail: bytes, scene: scene)
        }
    }
    private func submitted(_ id: String, status: String) {
        let callback: KuiklyRenderCallback? = withState {
            guard !invalidated, !released, ids.contains(id) else { return nil }
            if status == "cancelled" && cancelling.contains(id) { return nil }
            let submission = submissions.removeValue(forKey: id)
            let received = receivedBeforeSubmission.remove(id) != nil
            if status != "requested" || submission?.awaitsReceipt == false || received || bufferedAuthorization?.requestID != id && client?.hasPendingRequest(requestID: id) == false { ids.remove(id) }
            return submission?.callback ?? (status == "cancelled" ? listener : nil)
        }
        var result: [String: Any] = ["status": status]
        if status == "cancelled" { result["requestId"] = id }
        if active { deliver(result, callback: callback) }
    }
    private func receipt(_ value: WechatReceipt) {
        // 微信回跳可能早于 App 活跃；凭据交回 Renderer 前仍须保留原页面 owner。
        if value.kind == .authorization, value.errorCode == 0, UIApplication.shared.applicationState != .active {
            let owned = withState { () -> Bool in
                guard !invalidated, !released, let id = value.requestID, ids.contains(id) else { return false }
                bufferedAuthorization = value
                return true
            }
            guard owned else { return }
            if withState({ activationObserver == nil }) {
                let observer = NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification,
                    object: nil, queue: .main) { [weak self] _ in self?.flushAuthorization() }
                let retained = withState { () -> Bool in
                    guard !invalidated, !released else { return false }
                    activationObserver = observer
                    return true
                }
                if !retained { NotificationCenter.default.removeObserver(observer) }
            }
            return
        }
        // candidate 只用于投递到原页面，绝不提升成 SDK 证明的 requestId。
        let delivery = withState { () -> (id: String, callback: KuiklyRenderCallback?, token: UUID)? in
            guard !invalidated, !released, let id = value.requestID ?? value.candidateRequestID,
                  ids.contains(id), queuedReceipts[id] == nil else { return nil }
            let token = UUID()
            queuedReceipts[id] = token
            if submissions[id] != nil { receivedBeforeSubmission.insert(id) } else { ids.remove(id) }
            return (id, listener, token)
        }
        guard let delivery else { return }
        let kind: String
        switch value.kind {
        case .authorization: kind = "authorization"
        case .share: kind = "share"
        #if !GYC_WECHAT_LOGIN_SHARE_ONLY
        case .merchantTransfer: kind = "merchant_transfer"
        #endif
        }
        var result: [String: Any] = ["kind": kind,
            "errorCode": value.errorCode, "attribution": value.attribution == .verified ? "VERIFIED" : value.attribution == .singlePending ? "SINGLE_PENDING" : "UNATTRIBUTED"]
        result["requestId"] = value.requestID; result["candidateRequestId"] = value.candidateRequestID
        result["authorizationCode"] = value.authorizationCode
        #if !GYC_WECHAT_LOGIN_SHARE_ONLY
        result["pageResult"] = value.pageResult
        #endif
        if active { deliver(result, callback: delivery.callback, receiptDelivery: (delivery.id, delivery.token)) }
    }
    #if !GYC_WECHAT_LOGIN_SHARE_ONLY
    private func transferDiagnosticSink() -> WechatTransferDiagnosticSink? {
        guard hr_rootView != nil else { return nil }
        let token = withState { () -> UUID? in
            guard !invalidated, !released, listener != nil else { return nil }
            return diagnosticToken
        }
        guard let token else { return nil }
        // SDK completion 可能很晚，快照只保留监听代次，不持有 Renderer callback。
        return { [weak self] value in
            guard let self, let callback = self.withState({ self.diagnosticToken == token ? self.listener : nil }) else { return }
            var result: [String: Any] = ["event": "transfer_diagnostic", "platform": "ios", "stage": value.phase]
            result["reason"] = value.failureStage
            result["requestId"] = value.requestID
            result["sdkAccepted"] = value.sdkAccepted
            result["errorCode"] = value.errorCode
            result["pageResult"] = value.pageResult
            result["pagePayloadState"] = value.pagePayloadState?.rawValue
            result["callbackHandled"] = value.callbackHandled
            result["callbackSource"] = value.callbackSource
            result["installed"] = value.installed
            result["supported"] = value.supported
            result["elapsedMs"] = value.elapsedMs
            if value.phase == "callback" || value.phase == "callback_handled" { result["attribution"] = "UNATTRIBUTED" }
            self.deliver(result, callback: callback, diagnosticToken: token)
        }
    }
    #endif
    private func flushAuthorization() {
        guard UIApplication.shared.applicationState == .active else { return }
        let pending = withState { () -> (WechatReceipt?, NSObjectProtocol?) in
            let result = (bufferedAuthorization, activationObserver)
            bufferedAuthorization = nil; activationObserver = nil
            return result
        }
        if let observer = pending.1 { NotificationCenter.default.removeObserver(observer) }
        if let value = pending.0 { receipt(value) }
    }
    private func deliver(_ value: [String: Any], callback: KuiklyRenderCallback?, receiptDelivery: (id: String, token: UUID)? = nil,
                         diagnosticToken: UUID? = nil) {
        KuiklyRenderThreadManager.performOnContextQueue { [weak self] in
            guard let self, self.active, self.hr_rootView != nil else { return }
            #if !GYC_WECHAT_LOGIN_SHARE_ONLY
            if let diagnosticToken, !self.withState({ self.diagnosticToken == diagnosticToken }) { return }
            #endif
            if let receiptDelivery {
                let retained = self.withState { () -> Bool in
                    guard !self.invalidated, !self.released, self.queuedReceipts[receiptDelivery.id] == receiptDelivery.token else { return false }
                    self.queuedReceipts.removeValue(forKey: receiptDelivery.id)
                    return true
                }
                guard retained else { return }
            }
            callback?(value)
        }
    }
    public override func invalidate() {
        let resources = withState { () -> (WechatClient?, UUID?, OwnedRequests?, NSObjectProtocol?) in
            invalidated = true
            return takeResources()
        }
        // SDK dealloc 会调用此入口；Main 清理只捕获 client/token/ids，不能 retain module。
        let cleanup = { WechatModule.cleanup(resources) }
        if Thread.isMainThread { cleanup() } else { DispatchQueue.main.async(execute: cleanup) }
        super.invalidate()
    }
    /// 调用方持有 lifecycleLock，SDK 清理在释放锁之后执行。
    private func takeResources() -> (WechatClient?, UUID?, OwnedRequests?, NSObjectProtocol?) {
        guard !released else { return (nil, nil, nil, nil) }
        released = true
        let resources = (client, registration, ownership, activationObserver)
        activationObserver = nil; bufferedAuthorization = nil; queuedReceipts.removeAll()
        client = nil; registration = nil; listener = nil
        #if !GYC_WECHAT_LOGIN_SHARE_ONLY
        diagnosticToken = nil
        #endif
        submissions.removeAll(); receivedBeforeSubmission.removeAll(); cancelling.removeAll()
        return resources
    }
    private static func cleanup(_ resources: (WechatClient?, UUID?, OwnedRequests?, NSObjectProtocol?)) {
        if let observer = resources.3 { NotificationCenter.default.removeObserver(observer) }
        // 先取消，再解除 reservation；SDK 同步回调中的新 listener 也不能抢占旧 pending。
        for id in resources.2?.ids ?? [] { resources.0?.cancel(requestID: id) }
        resources.2?.ids.removeAll()
        if let token = resources.1 { resources.0?.removeModuleListener(token) }
    }
    private func release() { Self.cleanup(withState { takeResources() }) }
    private func onMain(_ action: @escaping () -> Void) { if Thread.isMainThread { action() } else { DispatchQueue.main.async(execute: action) } }
    public static func register() { precondition(NSClassFromString("GycWechat") == WechatModule.self) }
}
