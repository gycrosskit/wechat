import UIKit
import Foundation
import OpenKuiklyIOSRender
let native = WechatClient()
WechatModule.clientProvider = { native }
WechatModule.register(); precondition(WechatModule.moduleName() == "GycWechat")
#if GYC_WECHAT_LOGIN_SHARE_ONLY
let module = WechatModule()
var replies = [String]()
let reply: KuiklyRenderCallback = { replies.append(($0 as! [String: Any])["status"] as! String) }
_ = module.hrv_call(withMethod: "listen", params: "{\"transferDiagnostics\":true}", callback: { _ in })
_ = module.hrv_call(withMethod: "transfer", params: "{\"requestId\":\"transfer\",\"merchantId\":\"merchant\",\"appId\":\"app\",\"packageValue\":\"package\"}", callback: reply)
precondition(replies == ["unsupported"] && native.starts.isEmpty && !native.hasModuleOwner(requestID: "transfer"))
_ = module.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"auth\"}", callback: reply)
_ = module.hrv_call(withMethod: "image", params: "{\"requestId\":\"share\",\"data\":\"AQ==\",\"scene\":\"session\"}", callback: reply)
precondition(native.starts == ["auth", "share"])
native.emitSubmitted("auth", "requested"); native.emitSubmitted("share", "requested")
precondition(replies == ["unsupported", "requested", "requested"])
print("Production Swift login/share receiver: rejects transfer and submits authorization and image")
#else
let old = WechatModule(), next = WechatModule()
var oldReceipts = [[String: Any]](), nextReceipts = [[String: Any]](), submissions = [String](), acks = [String]()
_ = old.hrv_call(withMethod: "listen", params: "{}", callback: { oldReceipts.append($0 as! [String: Any]) })
_ = next.hrv_call(withMethod: "listen", params: "{\"restoredRequestId\":\"untrusted\"}", callback: { nextReceipts.append($0 as! [String: Any]) })
_ = old.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"one\"}", callback: { submissions.append(($0 as! [String: Any])["status"] as! String) })
precondition(submissions.isEmpty && native.starts == ["one"])
_ = next.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"one\"}", callback: { acks.append(($0 as! [String: Any])["status"] as! String) })
precondition(acks == ["busy"] && submissions.isEmpty)
// SDK receipt may precede send completion. Keep both callbacks and the original owner.
native.emit(WechatReceipt(requestID: nil, candidateRequestID: "one", kind: .share, errorCode: 0, attribution: .singlePending))
precondition(oldReceipts.count == 1 && nextReceipts.isEmpty)
precondition(oldReceipts[0]["requestId"] == nil && oldReceipts[0]["candidateRequestId"] as? String == "one" && oldReceipts[0]["attribution"] as? String == "SINGLE_PENDING")
native.emitSubmitted("one", "requested")
precondition(submissions == ["requested"])
_ = old.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"two\"}", callback: { submissions.append(($0 as! [String: Any])["status"] as! String) })
native.cancellationSucceeds = false
_ = old.hrv_call(withMethod: "cancel", params: "{\"requestId\":\"two\"}", callback: { acks.append(($0 as! [String: Any])["status"] as! String) })
precondition(submissions == ["requested"] && acks.last == "no_pending")
native.emitSubmitted("two", "requested"); precondition(submissions == ["requested", "requested"])
let semaphore = DispatchSemaphore(value: 0)
DispatchQueue.global().async { old.invalidate(); semaphore.signal() }
semaphore.wait()
native.emit(WechatReceipt(requestID: "two", candidateRequestID: nil, kind: .authorization, errorCode: 0, attribution: .verified))
precondition(oldReceipts.count == 1 && nextReceipts.isEmpty)
RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.03))
native.emit(WechatReceipt(requestID: nil, candidateRequestID: nil, kind: .merchantTransfer, errorCode: 0, attribution: .unattributed))
precondition(nextReceipts.isEmpty)
next.invalidate(); precondition(native.observers.isEmpty)
let cancelledCount = native.cancelled.count
old.invalidate(); next.invalidate(); precondition(native.cancelled.count == cancelledCount)
let queued = WechatModule(), queueDone = DispatchSemaphore(value: 0)
DispatchQueue.global().async {
    _ = queued.hrv_call(withMethod: "listen", params: "{}", callback: { _ in preconditionFailure("queued call survived invalidate") })
    queued.invalidate(); queueDone.signal()
}
queueDone.wait(); RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.03))
precondition(native.observers.isEmpty)
let racing = WechatModule()
native.duringRegistration = { racing.invalidate() }
_ = racing.hrv_call(withMethod: "listen", params: "{}", callback: nil)
native.duringRegistration = nil
precondition(native.observers.isEmpty)
native.cancellationSucceeds = true
var dying: WechatModule? = WechatModule()
weak var weakDying = dying
_ = dying?.hrv_call(withMethod: "listen", params: "{}", callback: { _ in })
_ = dying?.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"dying\"}", callback: nil)
let deallocDone = DispatchSemaphore(value: 0)
DispatchQueue.global().async { dying = nil; deallocDone.signal() }
deallocDone.wait(); precondition(weakDying == nil)
RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.03))
precondition(native.observers.isEmpty && native.cancelled.filter { $0 == "dying" }.count == 1)
// A destroyed owner remains reserved until its Main cleanup has cancelled the old pending.
let retiring = WechatModule(), replacement = WechatModule()
_ = retiring.hrv_call(withMethod: "listen", params: "{}", callback: { _ in })
_ = retiring.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"restore-race\"}", callback: nil)
native.trusted.insert("restore-race")
let retired = DispatchSemaphore(value: 0)
DispatchQueue.global().async { retiring.invalidate(); retired.signal() }
retired.wait()
assert(native.hasModuleOwner(requestID: "restore-race") && !native.canResume(requestID: "restore-race"))
_ = replacement.hrv_call(withMethod: "listen", params: "{\"restoredRequestId\":\"restore-race\"}", callback: { _ in preconditionFailure("new owner claimed before old cleanup") })
RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.03))
precondition(!native.hasModuleOwner(requestID: "restore-race") && native.cancelled.filter { $0 == "restore-race" }.count == 1)
replacement.invalidate()
// ContextQueue invalidation boundary.
let contextModule = WechatModule()
var contextReplies = 0
_ = contextModule.hrv_call(withMethod: "listen", params: "{}", callback: { _ in contextReplies += 1 })
KuiklyRenderThreadManager.paused = true
_ = contextModule.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"context\"}", callback: { _ in contextReplies += 1 })
native.emitSubmitted("context", "requested")
contextModule.invalidate()
KuiklyRenderThreadManager.paused = false; KuiklyRenderThreadManager.drain()
precondition(contextReplies == 0 && native.observers.isEmpty)
// End ContextQueue boundary.
print("Production Wechat Swift receiver: submit/receipt evidence, cancellation, repeated invalidate, queued/registration races and dealloc cleanup passed (SDK/render boundaries stubbed)")

// Submission-only images release Renderer ownership at SDK ack, including a nil callback.
func shareArguments(_ id: String) -> String {
    let args = ["requestId": id, "data": "AQ==", "thumbnail": "AQ==", "scene": "session",
        "url": "https://example.com", "title": "title", "description": ""]
    return String(data: try! JSONSerialization.data(withJSONObject: args), encoding: .utf8)!
}
let shareModule = WechatModule()
var shareReceipts = [[String: Any]](), shareStatuses = [String]()
_ = shareModule.hrv_call(withMethod: "listen", params: "{}", callback: { shareReceipts.append($0 as! [String: Any]) })
precondition(native.canCorrelateShareReceipt)
_ = shareModule.hrv_call(withMethod: "webpage", params: shareArguments("tracked-web"), callback: nil)
precondition(native.hasModuleOwner(requestID: "tracked-web"))
native.emitSubmitted("tracked-web", "requested")
precondition(native.hasModuleOwner(requestID: "tracked-web"))
native.emit(WechatReceipt(requestID: nil, candidateRequestID: "tracked-web", kind: .share, errorCode: 0, attribution: .singlePending))
precondition(!native.hasModuleOwner(requestID: "tracked-web") && shareReceipts.count == 1)
// Native 已结束旧候选，receiver 下次调用须清除旧 owner；取消旧 ID 不能触及新授权。
_ = shareModule.hrv_call(withMethod: "webpage", params: shareArguments("orphan-web"), callback: nil)
native.emitSubmitted("orphan-web", "requested")
precondition(native.hasModuleOwner(requestID: "orphan-web"))
native.pending.remove("orphan-web")
_ = shareModule.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"auth-with-orphan\"}", callback: nil)
precondition(!native.hasModuleOwner(requestID: "orphan-web"))
var orphanCancel = ""
_ = shareModule.hrv_call(withMethod: "cancel", params: "{\"requestId\":\"orphan-web\"}", callback: { orphanCancel = ($0 as! [String: Any])["status"] as! String })
precondition(orphanCancel == "no_pending" && native.hasPendingRequest(requestID: "auth-with-orphan"))
_ = shareModule.hrv_call(withMethod: "cancel", params: "{\"requestId\":\"auth-with-orphan\"}", callback: nil)
precondition(!native.hasPendingRequest(requestID: "auth-with-orphan"))
for id in ["image-one", "image-two", "image-three"] {
    _ = shareModule.hrv_call(withMethod: "image", params: shareArguments(id), callback: { shareStatuses.append(($0 as! [String: Any])["status"] as! String) })
    precondition(native.hasModuleOwner(requestID: id))
    native.emitSubmitted(id, "requested")
    precondition(!native.hasModuleOwner(requestID: id))
}
precondition(shareStatuses == ["requested", "requested", "requested"] && !native.canCorrelateShareReceipt)
_ = shareModule.hrv_call(withMethod: "image", params: shareArguments("nil-callback-image"), callback: nil)
native.emitSubmitted("nil-callback-image", "requested")
precondition(!native.hasModuleOwner(requestID: "nil-callback-image"))
_ = shareModule.hrv_call(withMethod: "webpage", params: shareArguments("unattributed-web"), callback: { shareStatuses.append(($0 as! [String: Any])["status"] as! String) })
precondition(native.hasModuleOwner(requestID: "unattributed-web"))
native.emit(WechatReceipt(requestID: nil, candidateRequestID: nil, kind: .share, errorCode: 0, attribution: .unattributed))
precondition(native.hasModuleOwner(requestID: "unattributed-web") && shareReceipts.count == 1)
native.emitSubmitted("unattributed-web", "requested")
precondition(!native.hasModuleOwner(requestID: "unattributed-web") && shareStatuses.count == 4)
_ = shareModule.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"auth-after-image\"}", callback: nil)
native.emitSubmitted("auth-after-image", "requested")
precondition(native.hasModuleOwner(requestID: "auth-after-image"))
native.emit(WechatReceipt(requestID: "auth-after-image", candidateRequestID: nil, kind: .authorization, errorCode: 0, attribution: .verified))
precondition(!native.hasModuleOwner(requestID: "auth-after-image") && shareReceipts.count == 2)
_ = shareModule.hrv_call(withMethod: "transfer", params: "{\"requestId\":\"unchanged-transfer\",\"merchantId\":\"merchant\",\"appId\":\"app\",\"packageValue\":\"package\"}", callback: nil)
native.emitSubmitted("unchanged-transfer", "requested")
precondition(native.hasModuleOwner(requestID: "unchanged-transfer"))
let beforeShareCleanup = native.cancelled.count
shareModule.invalidate()
precondition(native.cancelled.count == beforeShareCleanup + 1 && native.cancelled.last == "unchanged-transfer")
precondition(native.observers.isEmpty)
print("Production Swift receiver: image/nil-callback ownership released at ack, unattributed webpage releases, OAuth and transfer ownership preserved")

// A successful OAuth callback may arrive before the app is active and before send completion.
do {
    let client = WechatClient()
    WechatModule.clientProvider = { client }
    let module = WechatModule()
    var received = [[String: Any]]()
    _ = module.hrv_call(withMethod: "listen", params: "{}") { if let value = $0 as? [String: Any] { received.append(value) } }
    _ = module.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"inactive-auth\"}") { _ in }
    UIApplication.shared.applicationState = .inactive
    client.pending.remove("inactive-auth")
    client.emit(WechatReceipt(requestID: "inactive-auth", candidateRequestID: nil, kind: .authorization, errorCode: 0, attribution: .verified))
    client.emitSubmitted("inactive-auth", "requested")
    precondition(received.isEmpty)
    UIApplication.shared.applicationState = .active
    NotificationCenter.default.post(name: UIApplication.didBecomeActiveNotification, object: nil)
    precondition(received.count == 1 && received[0]["requestId"] as? String == "inactive-auth")
    module.invalidate()
}
do {
    let client = WechatClient()
    WechatModule.clientProvider = { client }
    let module = WechatModule()
    var received = 0
    _ = module.hrv_call(withMethod: "listen", params: "{}") { _ in received += 1 }
    _ = module.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"cancel-inactive\"}") { _ in }
    UIApplication.shared.applicationState = .inactive
    client.emit(WechatReceipt(requestID: "cancel-inactive", candidateRequestID: nil, kind: .authorization, errorCode: 0, attribution: .verified))
    client.pending.remove("cancel-inactive")
    client.cancellationHasPending = false
    var cancelled = false
    _ = module.hrv_call(withMethod: "cancel", params: "{\"requestId\":\"cancel-inactive\"}") {
        cancelled = ($0 as? [String: Any])?["status"] as? String == "cancelled"
    }
    precondition(cancelled, "已验证但尚未交付的凭据也属于此 Module 的可撤销资源")
    precondition(NotificationCenter.default.observerCount == 0, "取消缓冲凭据必须立即释放活跃态监听，不能等下次回前台")
    UIApplication.shared.applicationState = .active
    NotificationCenter.default.post(name: UIApplication.didBecomeActiveNotification, object: nil)
    precondition(received == 0)
    module.invalidate()
}
print("Production receiver defers inactive OAuth until activation; cancellation and early submission retain exact ownership")

// Replacement cancellation is control flow; after REQUESTED it must still reach the listen channel.
do {
    let client = WechatClient()
    WechatModule.clientProvider = { client }
    let module = WechatModule()
    var controls = [[String: Any]](), submissions = [String]()
    _ = module.hrv_call(withMethod: "listen", params: "{}") { controls.append($0 as! [String: Any]) }
    _ = module.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"waiting-replacement\"}") { submissions.append(($0 as! [String: Any])["status"] as! String) }
    client.pending.remove("waiting-replacement")
    client.emitSubmitted("waiting-replacement", "cancelled")
    precondition(submissions == ["cancelled"] && controls.isEmpty && !client.hasModuleOwner(requestID: "waiting-replacement"))
    _ = module.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"accepted-replacement\"}") { submissions.append(($0 as! [String: Any])["status"] as! String) }
    client.emitSubmitted("accepted-replacement", "requested")
    client.pending.remove("accepted-replacement")
    client.emitSubmitted("accepted-replacement", "cancelled")
    precondition(submissions == ["cancelled", "requested"] && controls.count == 1)
    precondition(controls[0]["status"] as? String == "cancelled" && controls[0]["requestId"] as? String == "accepted-replacement" && controls[0]["kind"] == nil)
    precondition(!client.hasModuleOwner(requestID: "accepted-replacement"))
    client.emitSubmitted("accepted-replacement", "cancelled")
    precondition(controls.count == 1)
    module.invalidate()
}
print("Production Swift receiver: replacement cancellation finishes pending submission or reaches listen as one control event")

// Native consumption is not Renderer delivery: only this request's queued receipt is revocable.
for inactive in [false, true] {
    for earlyReceipt in [false, true] {
        let client = WechatClient()
        WechatModule.clientProvider = { client }
        let module = WechatModule()
        var receipts = [[String: Any]](), acknowledgements = [String]()
        _ = module.hrv_call(withMethod: "listen", params: "{}") { receipts.append($0 as! [String: Any]) }
        _ = module.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"queued-auth\"}") { _ in }
        if !earlyReceipt { client.emitSubmitted("queued-auth", "requested") }
        KuiklyRenderThreadManager.paused = true
        UIApplication.shared.applicationState = inactive ? .inactive : .active
        client.pending.remove("queued-auth")
        client.emit(WechatReceipt(requestID: "queued-auth", candidateRequestID: nil, kind: .authorization,
            errorCode: 0, attribution: .verified, authorizationCode: "revoked-code"))
        if earlyReceipt { client.emitSubmitted("queued-auth", "requested") }
        if inactive {
            UIApplication.shared.applicationState = .active
            NotificationCenter.default.post(name: UIApplication.didBecomeActiveNotification, object: nil)
        }
        // Other kinds may be pending or already queued on this same Renderer.
        _ = module.hrv_call(withMethod: "webpage", params: shareArguments("parallel-share"), callback: nil)
        client.emitSubmitted("parallel-share", "requested")
        client.pending.remove("parallel-share")
        client.emit(WechatReceipt(requestID: nil, candidateRequestID: "parallel-share", kind: .share,
            errorCode: 0, attribution: .singlePending))
        _ = module.hrv_call(withMethod: "transfer", params: "{\"requestId\":\"parallel-transfer\",\"merchantId\":\"merchant\",\"appId\":\"app\",\"packageValue\":\"package\"}", callback: nil)
        client.emitSubmitted("parallel-transfer", "requested")
        client.cancellationHasPending = false
        client.duringCancellation = { KuiklyRenderThreadManager.drain() }
        _ = module.hrv_call(withMethod: "cancel", params: "{\"requestId\":\"queued-auth\"}") {
            acknowledgements.append(($0 as! [String: Any])["status"] as! String)
        }
        KuiklyRenderThreadManager.paused = false
        KuiklyRenderThreadManager.drain()
        precondition(acknowledgements == ["cancelled"], "尚未交付的 OAuth 回执必须仍能按 ID 取消")
        precondition(receipts.count == 1 && receipts[0]["candidateRequestId"] as? String == "parallel-share",
            "已取消 OAuth 不得交付凭据，也不能撤销其他请求的排队回执")
        precondition(!client.hasModuleOwner(requestID: "queued-auth") && client.hasModuleOwner(requestID: "parallel-transfer"))
        precondition(NotificationCenter.default.observerCount == 0)
        _ = module.hrv_call(withMethod: "cancel", params: "{\"requestId\":\"parallel-share\"}") {
            acknowledgements.append(($0 as! [String: Any])["status"] as! String)
        }
        precondition(acknowledgements.last == "no_pending", "已经交付的回执不能再伪造取消成功")
        client.duringCancellation = nil
        _ = module.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"delivered-auth\"}", callback: nil)
        client.emitSubmitted("delivered-auth", "requested")
        client.pending.remove("delivered-auth")
        client.emit(WechatReceipt(requestID: "delivered-auth", candidateRequestID: nil, kind: .authorization,
            errorCode: 0, attribution: .verified, authorizationCode: "delivered-code"))
        precondition(receipts.count == 2 && receipts[1]["authorizationCode"] as? String == "delivered-code")
        _ = module.hrv_call(withMethod: "cancel", params: "{\"requestId\":\"delivered-auth\"}") {
            acknowledgements.append(($0 as! [String: Any])["status"] as! String)
        }
        precondition(acknowledgements.last == "no_pending")
        module.invalidate()
        precondition(client.observers.isEmpty)
    }
}
print("Production Swift receiver: active/activation-flushed OAuth queue cancellation, early receipt, parallel share/transfer isolation and delivered no_pending passed")

// A cancelled queue entry cannot consume a later delivery even if a caller reuses its ID.
do {
    let client = WechatClient()
    WechatModule.clientProvider = { client }
    let module = WechatModule()
    var codes = [String](), acknowledgements = [String]()
    _ = module.hrv_call(withMethod: "listen", params: "{}") {
        if let code = ($0 as? [String: Any])?["authorizationCode"] as? String { codes.append(code) }
    }
    _ = module.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"reused-queued-id\"}", callback: nil)
    client.emitSubmitted("reused-queued-id", "requested")
    KuiklyRenderThreadManager.paused = true
    client.pending.remove("reused-queued-id")
    client.emit(WechatReceipt(requestID: "reused-queued-id", candidateRequestID: nil, kind: .authorization,
        errorCode: 0, attribution: .verified, authorizationCode: "old-code"))
    client.cancellationHasPending = false
    _ = module.hrv_call(withMethod: "cancel", params: "{\"requestId\":\"reused-queued-id\"}") {
        acknowledgements.append(($0 as! [String: Any])["status"] as! String)
    }
    _ = module.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"reused-queued-id\"}", callback: nil)
    client.emitSubmitted("reused-queued-id", "requested")
    client.pending.remove("reused-queued-id")
    client.emit(WechatReceipt(requestID: "reused-queued-id", candidateRequestID: nil, kind: .authorization,
        errorCode: 0, attribution: .verified, authorizationCode: "new-code"))
    KuiklyRenderThreadManager.paused = false
    KuiklyRenderThreadManager.drain()
    precondition(acknowledgements == ["cancelled"] && codes == ["new-code"],
        "旧排队回执不得借复用 ID 消耗新请求资格或交付旧凭据")
    module.invalidate()
}
do {
    let client = WechatClient()
    WechatModule.clientProvider = { client }
    let module = WechatModule()
    var codes = [String](), acknowledgements = [String]()
    _ = module.hrv_call(withMethod: "listen", params: "{}") {
        if let code = ($0 as? [String: Any])?["authorizationCode"] as? String { codes.append(code) }
    }
    _ = module.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"still-queued-id\"}", callback: nil)
    client.emitSubmitted("still-queued-id", "requested")
    KuiklyRenderThreadManager.paused = true
    client.pending.remove("still-queued-id")
    client.emit(WechatReceipt(requestID: "still-queued-id", candidateRequestID: nil, kind: .authorization,
        errorCode: 0, attribution: .verified, authorizationCode: "original-code"))
    _ = module.hrv_call(withMethod: "authorize", params: "{\"requestId\":\"still-queued-id\"}") {
        acknowledgements.append(($0 as! [String: Any])["status"] as! String)
    }
    KuiklyRenderThreadManager.paused = false
    KuiklyRenderThreadManager.drain()
    precondition(client.starts == ["still-queued-id"] && acknowledgements == ["busy"] && codes == ["original-code"],
        "同 ID 的回执仍排队时必须返回 busy，不能覆盖原交付资格")
    module.invalidate()
}
print("Production Swift receiver: queued receipt tokens isolate cancelled/reused IDs; duplicate queued ID returns busy")


// Optional diagnostics use a listener generation independent of the request lifetime.
do {
    let client = WechatClient()
    WechatModule.clientProvider = { client }
    let owner = WechatModule(), other = WechatModule(), optedOut = WechatModule()
    var ownerDiagnostics = [[String: Any]](), otherDiagnostics = [[String: Any]](), statuses = [String]()
    _ = owner.hrv_call(withMethod: "listen", params: "{\"transferDiagnostics\":true}") { ownerDiagnostics.append($0 as! [String: Any]) }
    _ = other.hrv_call(withMethod: "listen", params: "{\"transferDiagnostics\":true}") { otherDiagnostics.append($0 as! [String: Any]) }
    _ = optedOut.hrv_call(withMethod: "listen", params: "{\"transferDiagnostics\":1}") { _ in preconditionFailure("numeric value cannot opt in") }
    _ = optedOut.hrv_call(withMethod: "transfer", params: "{\"requestId\":\"opted-out-transfer\",\"merchantId\":\"merchant\",\"appId\":\"app\",\"packageValue\":\"package\"}", callback: nil)
    client.emitDiagnostic(.init(phase: "submission", requestID: "opted-out-transfer", sdkAccepted: false)) {
        client.pending.remove("opted-out-transfer")
        client.emitSubmitted("opted-out-transfer", "failed")
    }
    precondition(ownerDiagnostics.isEmpty && otherDiagnostics.isEmpty)
    _ = owner.hrv_call(withMethod: "transfer", params: "{\"requestId\":\"transfer-diag\",\"merchantId\":\"merchant\",\"appId\":\"app\",\"packageValue\":\"package\"}") {
        statuses.append(($0 as! [String: Any])["status"] as! String)
    }
    KuiklyRenderThreadManager.paused = true
    client.emitDiagnostic(.init(phase: "submission", requestID: "transfer-diag", sdkAccepted: true, installed: true, supported: true, elapsedMs: 25)) {
        client.pending.remove("transfer-diag")
        client.emitSubmitted("transfer-diag", "requested")
    }
    precondition(!client.hasModuleOwner(requestID: "transfer-diag") && ownerDiagnostics.isEmpty)
    KuiklyRenderThreadManager.paused = false; KuiklyRenderThreadManager.drain()
    precondition(statuses == ["requested"] && ownerDiagnostics.count == 1 && otherDiagnostics.isEmpty)
    let submission = ownerDiagnostics[0]
    precondition(submission["event"] as? String == "transfer_diagnostic" && submission["platform"] as? String == "ios"
        && submission["stage"] as? String == "submission" && submission["sdkAccepted"] as? Bool == true
        && submission["installed"] as? Bool == true && submission["supported"] as? Bool == true && submission["elapsedMs"] as? Int == 25)
    client.emitDiagnostic(.init(phase: "callback", errorCode: -2, errorMessage: "private SDK payload", pageResult: "cancel", callbackSource: "open_url", pagePayloadState: .recognized))
    precondition(ownerDiagnostics.count + otherDiagnostics.count == 2)
    let callback = otherDiagnostics.last ?? ownerDiagnostics.last!
    precondition(callback["stage"] as? String == "callback" && callback["attribution"] as? String == "UNATTRIBUTED"
        && callback["requestId"] == nil && callback["errorMessage"] == nil && callback["errorCode"] as? Int32 == -2
        && callback["pagePayloadState"] as? String == "RECOGNIZED")
    other.invalidate()
    let beforeRelisten = ownerDiagnostics.count
    var replacementEvents = 0
    client.emitDiagnostic(.init(phase: "callback_handled", callbackHandled: false)) {
        _ = owner.hrv_call(withMethod: "listen", params: "{\"transferDiagnostics\":true}") { _ in replacementEvents += 1 }
    }
    precondition(ownerDiagnostics.count == beforeRelisten && replacementEvents == 0,
        "captured diagnostic cannot reach either generation after listener replacement")
    KuiklyRenderThreadManager.paused = true
    client.emitDiagnostic(.init(phase: "callback_handled", callbackHandled: false, callbackSource: "universal_link"))
    _ = owner.hrv_call(withMethod: "listen", params: "{}") { _ in preconditionFailure("old diagnostic cannot reach replacement listener") }
    KuiklyRenderThreadManager.paused = false; KuiklyRenderThreadManager.drain()
    precondition(ownerDiagnostics.count == beforeRelisten && replacementEvents == 0)
    client.emitDiagnostic(.init(phase: "callback_handled", callbackHandled: false))
    owner.invalidate(); optedOut.invalidate()
    precondition(client.observers.isEmpty)
}
print("Production Swift receiver: transfer diagnostics opt-in, original owner, single unattributed receiver, and listener generation passed")
#endif
