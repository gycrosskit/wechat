package io.github.gycrosskit.wechat

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.tencent.mm.opensdk.constants.Build
import com.tencent.mm.opensdk.modelbase.BaseReq
import com.tencent.mm.opensdk.modelbase.BaseResp
import com.tencent.mm.opensdk.modelbiz.WXOpenBusinessView
import com.tencent.mm.opensdk.modelmsg.*
import com.tencent.mm.opensdk.openapi.IWXAPIEventHandler
import com.tencent.mm.opensdk.openapi.WXAPIFactory
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONObject

actual val supportsMerchantTransferReceiptOwnership: Boolean = true

private const val MERCHANT_TRANSFER = "requestMerchantTransfer"

/** 宿主 Application 持有唯一非空 appId 实例，固定 wxapi Activity 把 Intent 交给 handleIntent；后台入口自动排队到 Main，store 同步读写也在 Main。 */
class AndroidWechatClient(context: Context, appId: String, listener: WechatListener? = null, store: WechatRequestStore? = null) : WechatClient {
    private val main = Handler(Looper.getMainLooper())
    private val images = Executors.newSingleThreadExecutor()
    private val session by lazy { checkMain(); WechatSession(store) }
    private class Owner(val listener: WechatListener)
    private class Request(val id: String, val owner: Owner?, val merchantTransfer: Boolean = false) {
        val transaction = UUID.randomUUID().toString()
        var cancelled = false
    }
    private class ModuleRegistration(
        val ids: Set<String>,
        val diagnostics: ((WechatTransferDiagnostic) -> Unit)?,
    )
    @Volatile private var desiredOwner = listener?.let(::Owner)
    private var activeOwner = desiredOwner
    private val queued = mutableMapOf<String, Request>()
    private val cancelledBeforeBegin = mutableSetOf<String>()
    private val currentRequests = mutableMapOf<WechatKind, Request>()
    private val moduleListeners = mutableMapOf<WechatListener, ModuleRegistration>()
    private val receipts = mutableListOf<Pair<WechatListener?, WechatReceipt>>()
    private val application = context.applicationContext
    private val api by lazy { checkMain(); WXAPIFactory.createWXAPI(application, appId, true) }
    private val registered by lazy { checkMain(); api.registerApp(appId) }
    init { require(appId.isNotBlank()) }

    /** 可选排障观察者；事件在 Main 异步投递，独立于业务提交和回执。 */
    @Volatile var transferDiagnostics: ((WechatTransferDiagnostic) -> Unit)? = null

    /** 替换提交监听；暂存回执只回放给原 listener 或此前无 owner 的回执。 */
    fun attach(listener: WechatListener) {
        val owner = Owner(listener)
        desiredOwner = owner
        onMain {
            if (desiredOwner !== owner) return@onMain
            activeOwner = owner
            val buffered = receipts.filter { it.first == null || it.first === listener }
            for (entry in buffered) {
                if (desiredOwner !== owner) break
                receipts.remove(entry)
                listener.onReceipt(entry.second)
            }
        }
    }
    /** 撤销监听但保留各类型当前请求；迟到回执最多缓存 64 笔并保持原 owner。 */
    fun detach() {
        desiredOwner = null
        onMain { if (desiredOwner == null) activeOwner = null }
    }
    /** Main：Renderer 只观察自己持有的 ID，不替换宿主 attach listener。ids 由该 Renderer 在 Main 维护。 */
    fun addModuleListener(listener: WechatListener, ids: Set<String>) = addModuleListener(listener, ids, null)

    /** Main：可选诊断随本次 Renderer 注册生命周期投递。 */
    fun addModuleListener(listener: WechatListener, ids: Set<String>, diagnostics: ((WechatTransferDiagnostic) -> Unit)?) {
        checkMain()
        val registration = ModuleRegistration(ids, diagnostics)
        moduleListeners[listener] = registration
        for (entry in receipts.toList()) {
            if (moduleListeners[listener] !== registration) break
            if (entry.second.requestId in ids) {
                receipts.remove(entry)
                listener.onReceipt(entry.second)
            }
        }
    }
    /** Main：移除本 Renderer，不撤销宿主或其他 Renderer 的监听。 */
    fun removeModuleListener(listener: WechatListener) { checkMain(); moduleListeners.remove(listener) }
    /** Main：不同 Renderer 不能同时持有同一 ID。 */
    fun hasModuleOwner(requestId: String): Boolean { checkMain(); return moduleListeners.values.any { requestId in it.ids } }
    /** Main：查询真实等待，receiver 遇到 SDK 异常时不能把仍在途的提交伪造成失败。 */
    fun hasPendingRequest(requestId: String): Boolean { checkMain(); return session.isCurrent(requestId) }
    /** Main：仅认领已由可信 store 恢复/缓冲且尚无 Renderer 持有的请求，不导入页面快照。 */
    fun canResume(requestId: String): Boolean {
        checkMain()
        return !hasModuleOwner(requestId) &&
            (hasPendingRequest(requestId) || receipts.any { it.second.requestId == requestId })
    }
    /** 同步兼容入口仅限 Main；沿用 false 表示未处理（含 SDK 异常）。精确异常用 Result 重载。 */
    fun handleIntent(intent: Intent): Boolean {
        checkMain()
        return runCatching { handleIntentOnMain(intent) }.getOrDefault(false)
    }
    /** callback 在主线程返回 SDK 实际 Boolean 或初始化/处理异常，不阻塞且不以 false 冒充异常。 */
    fun handleIntent(intent: Intent, callback: (Result<Boolean>) -> Unit) {
        val copy = Intent(intent)
        onMain { callback(runCatching { handleIntentOnMain(copy) }) }
    }
    private fun handleIntentOnMain(intent: Intent): Boolean {
        checkMain()
        val transferPending = currentRequests.containsKey(WechatKind.MERCHANT_TRANSFER)
        var callbackSeen = false
        var transferSeen = false
        val handler = object : IWXAPIEventHandler {
            override fun onReq(req: BaseReq) { onMain { callbackSeen = true } }
            override fun onResp(resp: BaseResp) = onMain {
                callbackSeen = true
                if (resp is WXOpenBusinessView.Resp && resp.businessType == MERCHANT_TRANSFER) transferSeen = true
                handleResponse(resp)
            }
        }
        val startedAt = SystemClock.elapsedRealtime()
        val result = runCatching {
            registered // 冷启动仍尝试注册，SDK handleIntent 的返回值独立记录。
            api.handleIntent(intent, handler)
        }
        if (transferSeen || (!callbackSeen && transferPending)) diagnose {
            val exception = result.exceptionOrNull()
            WechatTransferDiagnostic(
                phase = "callback_handled",
                failureStage = exception?.let { "sdk_exception" },
                callbackHandled = result.getOrNull(),
                exceptionType = exception?.javaClass?.simpleName,
                elapsedMs = SystemClock.elapsedRealtime() - startedAt,
            )
        }
        return result.getOrThrow()
    }
    override fun authorize(requestId: String) = submit(requestId) { request ->
        val state = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
        if (begin(request, WechatKind.AUTHORIZATION, state)) {
            send(request, SendAuth.Req().apply { scope = "snsapi_userinfo"; this.state = state })
        }
    }
    override fun shareImage(requestId: String, data: ByteArray, scene: WechatScene, recipientId: String?, senderOpenId: String?) {
        // 入队前取得快照，调用方随后修改数组不能改变已提交内容。
        val copy = if (data.size in 1..MAX_WECHAT_IMAGE) data.copyOf() else byteArrayOf()
        submit(requestId) { request ->
            if (recipientId != null && (recipientId.isBlank() || scene != WechatScene.SESSION)) { submitted(request, WechatStatus.INVALID_CONTENT); return@submit }
            if (recipientId != null && (api.wxAppSupportAPI < Build.SEND_TO_SPECIFIED_CONTACT_SDK_INT || senderOpenId.isNullOrBlank())) { submitted(request, WechatStatus.UNSUPPORTED); return@submit }
            if (copy.isEmpty() || copy.size > MAX_WECHAT_IMAGE) { submitted(request, WechatStatus.INVALID_CONTENT); return@submit }
            if (copy.size > 10 * 1024 * 1024 && api.wxAppSupportAPI < Build.SEND_25M_IMAGE_SDK_INT) { submitted(request, WechatStatus.UNSUPPORTED); return@submit }
            if (!begin(request, WechatKind.SHARE, submissionOnly = true)) return@submit
            images.execute {
                val thumb = runCatching { thumbnail(copy) }.getOrNull()
                onMain {
                    if (request.cancelled || !session.isCurrent(request.id)) return@onMain
                    if (thumb == null) { fail(request, WechatStatus.INVALID_CONTENT); return@onMain }
                    sendShare(request, WXMediaMessage(WXImageObject(copy)).apply { thumbData = thumb }, scene, recipientId, senderOpenId)
                }
            }
        }
    }
    override fun shareWebPage(requestId: String, url: String, title: String, description: String, thumbnail: ByteArray, scene: WechatScene) {
        val copy = if (thumbnail.size in 1..MAX_WECHAT_IMAGE) thumbnail.copyOf() else byteArrayOf()
        submit(requestId) { request ->
            val uri = runCatching { Uri.parse(url) }.getOrNull()
            if (uri == null || uri.scheme?.lowercase() !in listOf("http", "https") || uri.host.isNullOrBlank() || uri.userInfo != null || url.toByteArray().size > 10 * 1024 || copy.isEmpty() || copy.size > MAX_WECHAT_IMAGE) {
                submitted(request, WechatStatus.INVALID_CONTENT); return@submit
            }
            if (!begin(request, WechatKind.SHARE)) return@submit
            images.execute {
                val thumb = runCatching { thumbnail(copy) }.getOrNull()
                onMain {
                    if (request.cancelled || !session.isCurrent(request.id)) return@onMain
                    if (thumb == null) { fail(request, WechatStatus.INVALID_CONTENT); return@onMain }
                    sendShare(request, WXMediaMessage(WXWebpageObject().apply { webpageUrl = url }).apply {
                        this.title = wechatText(title, 256, 512); this.description = wechatText(description, 512, 1024); thumbData = thumb
                    }, scene)
                }
            }
        }
    }
    override fun openMerchantTransfer(requestId: String, merchantId: String, appId: String, packageValue: String) =
        submit(requestId, merchantTransfer = true) { request ->
            if (request.id in cancelledBeforeBegin || merchantId.isBlank() || appId.isBlank() || packageValue.isBlank()) {
                rejectPreflight(request, WechatStatus.INVALID_CONTENT, "invalid_request")
                return@submit
            }
            // 未安装时 getWXAppSupportAPI 也会返回 0，先检查安装才能区分两种失败。
            var supportApi: Int? = null
            val stage = try {
                when {
                    !api.isWXAppInstalled -> "not_installed"
                    api.wxAppSupportAPI.also { supportApi = it } < 0x28002d33 -> "unsupported"
                    !registered -> "registration_failed"
                    else -> null
                }
            } catch (error: Exception) {
                rejectPreflight(request, WechatStatus.FAILED, "sdk_exception", supportApi, error)
                return@submit
            }
            if (stage != null) {
                val status = when (stage) {
                    "not_installed" -> WechatStatus.NOT_INSTALLED
                    "unsupported" -> WechatStatus.UNSUPPORTED
                    else -> WechatStatus.FAILED
                }
                rejectPreflight(request, status, stage, supportApi)
                return@submit
            }
            if (!recordPendingRequest(request, WechatKind.MERCHANT_TRANSFER)) return@submit
            send(request, WXOpenBusinessView.Req().apply {
                businessType = MERCHANT_TRANSFER
                query = "mchId=${Uri.encode(merchantId)}&appId=${Uri.encode(appId)}&package=${Uri.encode(packageValue)}"
            }, supportApi)
        }
    override fun cancel(requestId: String) { cancel(requestId) {} }
    /** Main callback 返回真实取消结果；存储失败保留 pending，不能伪造终态。 */
    fun cancel(requestId: String, callback: (Result<Boolean>) -> Unit) = onMain {
        val waiting = synchronized(queued) { queued[requestId] }
        val request = currentRequests.values.firstOrNull { it.id == requestId }
        val cancelQueued = waiting != null && !waiting.cancelled
        if (waiting != null && cancelQueued) {
            waiting.cancelled = true
            cancelledBeforeBegin.add(requestId)
        }
        // 恢复后优先清除可信 pending，避免同 ID 的排队重复请求遮蔽冷启动记录。
        // 清除失败不是原提交终态；保留 pending/owner，让迟回执或取消重试继续匹配。
        val cancelled = try { session.cancel(requestId) } catch (error: Exception) { callback(Result.failure(error)); return@onMain }
        if (cancelled) {
            receipts.removeAll { it.second.requestId == requestId }
            request?.cancelled = true
            currentRequests.entries.removeAll { it.value === request }
            submitted(request ?: Request(requestId, desiredOwner), WechatStatus.CANCELLED)
        } else if (waiting != null && cancelQueued) {
            submitted(waiting, WechatStatus.CANCELLED)
        } else receipts.removeAll { it.second.requestId == requestId }
        callback(Result.success(cancelled || cancelQueued))
    }
    private fun submit(id: String, merchantTransfer: Boolean = false, action: (Request) -> Unit) {
        val request = Request(id, desiredOwner, merchantTransfer)
        if (id.isBlank() || id.length > 128) {
            onMain { rejectPreflight(request, WechatStatus.INVALID_CONTENT, "invalid_request") }
            return
        }
        val inserted = synchronized(queued) { if (id in queued) false else { queued[id] = request; true } }
        onMain {
            if (!inserted) { rejectPreflight(request, WechatStatus.INVALID_CONTENT, "invalid_request"); return@onMain }
            synchronized(queued) { queued.remove(id) }
            if (!request.cancelled) action(request)
        }
    }
    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post { action() }
    }
    private fun hasDiagnosticObserver() = transferDiagnostics != null || moduleListeners.values.any { it.diagnostics != null }

    private inline fun diagnose(event: () -> WechatTransferDiagnostic) {
        if (!hasDiagnosticObserver()) return
        val observer = transferDiagnostics
        val detail = event()
        val owner = moduleListeners.entries.firstOrNull { (_, registration) ->
            registration.diagnostics != null && (detail.requestId == null || detail.requestId in registration.ids)
        }
        val renderer = owner?.key
        val registration = owner?.value
        if (renderer == null && observer == null) return
        // 观察者可以重入宿主；等当前 SDK 操作落定后再投递，避免改变在途状态。
        main.post {
            if (observer != null && transferDiagnostics === observer) runCatching { observer(detail) }
            if (renderer != null && moduleListeners[renderer] === registration) runCatching { registration?.diagnostics?.invoke(detail) }
        }
    }
    private fun rejectPreflight(
        request: Request,
        status: WechatStatus,
        stage: String,
        supportApi: Int? = null,
        error: Exception? = null,
    ) {
        if (request.merchantTransfer) diagnose {
            WechatTransferDiagnostic(
                phase = "preflight",
                requestId = request.id,
                failureStage = stage,
                supportApi = supportApi,
                exceptionType = error?.javaClass?.simpleName,
            )
        }
        submitted(request, status)
    }
    private fun submitted(request: Request, status: WechatStatus) {
        moduleListeners.toList().forEach { (listener, registration) ->
            if (moduleListeners[listener] === registration && request.id in registration.ids) listener.onSubmitted(request.id, status)
        }
        val owner = activeOwner
        if (owner === desiredOwner && (request.owner == null || request.owner.listener === owner?.listener)) owner?.listener?.onSubmitted(request.id, status)
    }
    private fun handleResponse(resp: BaseResp) {
        checkMain()
        val kind = when (resp) {
            is SendAuth.Resp -> WechatKind.AUTHORIZATION
            is SendMessageToWX.Resp -> WechatKind.SHARE
            is WXOpenBusinessView.Resp -> if (resp.businessType == MERCHANT_TRANSFER) WechatKind.MERCHANT_TRANSFER else return
            else -> return
        }
        val pending = try { session.consume(resp.transaction, kind, (resp as? SendAuth.Resp)?.state) } catch (_: Exception) { null }
        if (pending == null && (kind != WechatKind.MERCHANT_TRANSFER || !hasDiagnosticObserver())) return
        var pagePayloadState = WechatTransferPagePayloadState.MISSING
        val page = (resp as? WXOpenBusinessView.Resp)?.extMsg?.let { raw ->
            runCatching {
                val parsed = JSONObject(raw)
                pagePayloadState = when {
                    !parsed.has("result") -> WechatTransferPagePayloadState.MISSING
                    parsed.opt("result") is String && parsed.optString("result") in setOf("success", "fail", "cancel") -> WechatTransferPagePayloadState.RECOGNIZED
                    else -> WechatTransferPagePayloadState.UNKNOWN
                }
                parsed.optString("result").takeIf(String::isNotBlank)
            }.onFailure { pagePayloadState = WechatTransferPagePayloadState.PARSE_FAILED }.getOrNull()
        }
        if (kind == WechatKind.MERCHANT_TRANSFER) diagnose {
            WechatTransferDiagnostic(
                phase = "callback",
                requestId = pending?.requestId,
                errorCode = resp.errCode,
                errorMessage = resp.errStr,
                pageResult = page?.takeIf { it == "success" || it == "fail" || it == "cancel" },
                transactionMatched = pending != null,
                pagePayloadState = pagePayloadState,
            )
        }
        if (pending == null) return
        val request = currentRequests.remove(kind)
        val owner = request?.owner
        val code = (resp as? SendAuth.Resp)?.code?.takeIf { resp.errCode == 0 && it.isNotBlank() }
        deliver(WechatReceipt(pending.requestId, kind, if (kind == WechatKind.AUTHORIZATION && resp.errCode == 0 && code == null) -1 else resp.errCode, code, page), owner)
    }
    private fun deliver(receipt: WechatReceipt, requestOwner: Owner?) {
        var deliveredToModule = false
        moduleListeners.toList().forEach { (listener, registration) ->
            if (moduleListeners[listener] === registration && receipt.requestId in registration.ids) {
                deliveredToModule = true
                listener.onReceipt(receipt)
            }
        }
        val owner = activeOwner
        if (owner != null && owner === desiredOwner && (requestOwner == null || owner.listener === requestOwner.listener)) owner.listener.onReceipt(receipt)
        else if (!deliveredToModule) {
            // ponytail: 最多缓存 64 笔归一回执；有原 owner 时仅允许同一 listener 重新 attach 回放。
            if (receipts.size == 64) receipts.removeAt(0)
            receipts.add(requestOwner?.listener to receipt)
        }
    }
    private fun begin(request: Request, kind: WechatKind, state: String? = null, submissionOnly: Boolean = false): Boolean {
        if (request.id in cancelledBeforeBegin) { submitted(request, WechatStatus.INVALID_CONTENT); return false }
        val unavailable = runCatching {
            if (!registered) WechatStatus.FAILED else if (!api.isWXAppInstalled) WechatStatus.NOT_INSTALLED else null
        }.getOrElse { WechatStatus.FAILED }
        if (unavailable != null) { submitted(request, unavailable); return false }
        return recordPendingRequest(request, kind, state, submissionOnly)
    }
    private fun recordPendingRequest(request: Request, kind: WechatKind, state: String? = null, submissionOnly: Boolean = false): Boolean {
        val previous = try { session.current(kind) } catch (error: Exception) {
            rejectPreflight(request, WechatStatus.FAILED, "pending_state", error = error)
            return false
        }
        val rejected = try { session.begin(request.id, request.transaction, kind, state, submissionOnly) } catch (_: Exception) { WechatStatus.FAILED }
        if (rejected != null) {
            rejectPreflight(request, rejected, if (rejected == WechatStatus.INVALID_CONTENT) "invalid_request" else "pending_state")
            return false
        }
        val old = currentRequests.put(kind, request)
        if (previous != null) {
            old?.cancelled = true
            receipts.removeAll { it.second.requestId == previous.requestId }
            // 先安装新轮再通知旧轮；取消回调重入时不能把第三轮覆盖掉。
            submitted(old ?: Request(previous.requestId, null), WechatStatus.CANCELLED)
        }
        return !request.cancelled && session.isCurrent(request.id)
    }
    private fun sendShare(request: Request, message: WXMediaMessage, scene: WechatScene, recipientId: String? = null, senderOpenId: String? = null) {
        if (scene == WechatScene.TIMELINE && api.wxAppSupportAPI < Build.TIMELINE_SUPPORTED_SDK_INT) { fail(request, WechatStatus.UNSUPPORTED); return }
        send(request, SendMessageToWX.Req().apply {
            this.message = message
            this.scene = when {
                recipientId != null -> SendMessageToWX.Req.WXSceneSpecifiedContact
                scene == WechatScene.TIMELINE -> SendMessageToWX.Req.WXSceneTimeline
                else -> SendMessageToWX.Req.WXSceneSession
            }
            userOpenId = recipientId
            if (recipientId != null) openId = senderOpenId
        })
    }
    private fun send(request: Request, sdkRequest: BaseReq, supportApi: Int? = null) {
        if (request.cancelled || !session.isCurrent(request.id)) return
        sdkRequest.transaction = request.transaction
        val startedAt = if (request.merchantTransfer) SystemClock.elapsedRealtime() else null
        var checkArgsPassed: Boolean? = null
        val result = runCatching {
            val valid = sdkRequest.checkArgs()
            checkArgsPassed = valid
            if (valid) api.sendReq(sdkRequest) else null
        }
        val accepted = result.getOrNull()
        if (request.merchantTransfer) diagnose {
            val exception = result.exceptionOrNull()
            val stage = when {
                exception != null -> "sdk_exception"
                accepted == null -> "request_check_failed"
                !accepted -> "send_rejected"
                else -> null
            }
            WechatTransferDiagnostic(
                phase = "submission",
                requestId = request.id,
                failureStage = stage,
                sdkAccepted = accepted,
                supportApi = supportApi,
                exceptionType = exception?.javaClass?.simpleName,
                checkArgsPassed = checkArgsPassed,
                elapsedMs = startedAt?.let { SystemClock.elapsedRealtime() - it },
            )
        }
        if (request.cancelled) return
        if (accepted == true) {
            session.finishSubmission(request.id)
            if (!session.isCurrent(request.id)) currentRequests.entries.removeAll { it.value === request }
            submitted(request, WechatStatus.REQUESTED)
        } else fail(request, WechatStatus.FAILED)
    }
    private fun fail(request: Request, status: WechatStatus) {
        if (request.cancelled) return
        val cleared = runCatching { session.cancel(request.id) }.getOrDefault(false)
        if (cleared) currentRequests.entries.removeAll { it.value === request }
        submitted(request, if (cleared) status else WechatStatus.FAILED)
    }
    private fun checkMain() { check(Looper.myLooper() == Looper.getMainLooper()) { "WeChat must run on main thread" } }
    private fun thumbnail(data: ByteArray): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 320) sample *= 2
        val image = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        try {
            val output = ByteArrayOutputStream()
            for (quality in 90 downTo 10 step 10) {
                output.reset(); image.compress(Bitmap.CompressFormat.JPEG, quality, output)
                if (output.size() <= 32 * 1024) return output.toByteArray()
            }
            return null
        } finally { image.recycle() }
    }
}
