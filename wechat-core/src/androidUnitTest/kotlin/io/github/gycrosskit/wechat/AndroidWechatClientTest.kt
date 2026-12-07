package io.github.gycrosskit.wechat

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import org.json.JSONObject
import io.github.gycrosskit.wechat.kuikly.AndroidWechatModule
import com.tencent.mm.opensdk.modelbase.BaseReq
import com.tencent.mm.opensdk.modelbase.BaseResp
import com.tencent.mm.opensdk.modelbiz.WXOpenBusinessView
import com.tencent.mm.opensdk.modelmsg.SendAuth
import com.tencent.mm.opensdk.modelmsg.SendMessageToWX
import com.tencent.mm.opensdk.modelmsg.WXImageObject
import com.tencent.mm.opensdk.openapi.IWXAPI
import com.tencent.mm.opensdk.openapi.IWXAPIEventHandler
import com.tencent.mm.opensdk.openapi.WXAPIFactory
import com.tencent.mm.opensdk.constants.Build
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [WechatFactoryShadow::class], instrumentedPackages = ["com.tencent.mm.opensdk"])
@LooperMode(LooperMode.Mode.PAUSED)
class AndroidWechatClientTest {
    private val listener = RecordingListener()
    private val store = MainStore()
    private lateinit var client: AndroidWechatClient

    @Before fun setup() {
        WechatFactoryShadow.reset()
        client = AndroidWechatClient(RuntimeEnvironment.getApplication(), "app-id", listener, store)
    }

    @Test fun backgroundConstructionAndAuthorizationUseMainAndRealAcceptance() {
        background { client = AndroidWechatClient(RuntimeEnvironment.getApplication(), "app-id", listener, store); client.authorize("auth") }
        assertEquals(0, WechatFactoryShadow.created)
        assertEquals(0, store.loads)
        assertTrue(listener.submitted.isEmpty())
        idle()
        assertEquals(1, WechatFactoryShadow.created)
        assertEquals(1, store.loads)
        assertEquals(listOf("auth" to WechatStatus.REQUESTED), listener.submitted)
        assertTrue(WechatFactoryShadow.sent.single() is SendAuth.Req)
        assertTrue(listener.receipts.isEmpty())
        val response = authResponse()
        background { WechatFactoryShadow.respond(response) }
        assertTrue(listener.receipts.isEmpty())
        idle()
        assertEquals("auth", listener.receipts.single().requestId)
        assertEquals("server-code", listener.receipts.single().authorizationCode)
        assertNull(store.saved)
    }

    @Test fun sdkRejectionAndStoreFailureDoNotInventRequested() {
        WechatFactoryShadow.accepted = false
        client.authorize("rejected")
        assertEquals(listOf("rejected" to WechatStatus.FAILED), listener.submitted)
        assertNull(store.saved)
        WechatFactoryShadow.accepted = true
        store.failSave = true
        client.authorize("storage")
        assertEquals("storage" to WechatStatus.FAILED, listener.submitted.last())
        assertEquals(1, WechatFactoryShadow.sent.size)
    }

    @Test fun unreadableJournalReportsFailureWithoutOpeningWechat() {
        store.failLoad = true
        client.authorize("unreadable")
        assertEquals(listOf("unreadable" to WechatStatus.FAILED), listener.submitted)
        assertTrue(WechatFactoryShadow.sent.isEmpty())
    }

    @Test fun cancelledQueuedSharingAndTransferNeverReachSdk() {
        background {
            client.shareImage("image", image(), WechatScene.SESSION)
            client.shareWebPage("web", "https://example.com", "title", "description", image(), WechatScene.SESSION)
            client.openMerchantTransfer("transfer", "merchant", "app-id", "package")
        }
        client.cancel("image"); client.cancel("web"); client.cancel("transfer")
        idle()
        assertEquals(listOf("image", "web", "transfer"), listener.submitted.map { it.first })
        assertTrue(listener.submitted.all { it.second == WechatStatus.CANCELLED })
        assertTrue(WechatFactoryShadow.sent.isEmpty())
    }

    @Test fun mainCompatibilityAndHandleIntentReturnActualSdkBoolean() {
        client.authorize("main")
        assertEquals(WechatStatus.REQUESTED, listener.submitted.single().second)
        WechatFactoryShadow.handled = false
        assertFalse(client.handleIntent(Intent()))
        WechatFactoryShadow.handled = true
        assertTrue(client.handleIntent(Intent()))
        var result: Boolean? = null
        background { client.handleIntent(Intent()) { assertMain(); result = it.getOrThrow() } }
        assertNull(result)
        idle()
        assertEquals(true, result)
        WechatFactoryShadow.handleFailure = true
        assertFalse(client.handleIntent(Intent()))
        var failure: Throwable? = null
        background { client.handleIntent(Intent()) { assertMain(); failure = it.exceptionOrNull() } }
        idle()
        assertTrue(failure is IllegalStateException)
        background { assertFailsWith<IllegalStateException> { client.handleIntent(Intent()) } }
    }

    @Test fun repeatedModuleTransfersBoundOldOwnersWithoutBlocking() {
        client.handleIntent(Intent())
        val module = AndroidWechatModule(client)
        val submitted = mutableListOf<String>()
        val receipts = mutableListOf<String>()
        module.call("listen", "{}") { receipts += it as String }
        repeat(3) { index ->
            val params = JSONObject().put("requestId", "retry-$index").put("merchantId", "merchant")
                .put("appId", "app").put("packageValue", "package")
            module.call("transfer", params.toString()) { submitted += JSONObject(it as String).getString("status") }
        }
        assertEquals(3, submitted.size)
        assertTrue(submitted.all { it == "requested" })
        assertFalse(client.hasModuleOwner("retry-0"))
        assertTrue(client.hasModuleOwner("retry-2"))
        WechatFactoryShadow.respond(WXOpenBusinessView.Resp().apply {
            transaction = WechatFactoryShadow.sent.first().transaction; businessType = "requestMerchantTransfer"
        })
        assertEquals(listOf("retry-0", "retry-1"), receipts.map { JSONObject(it).getString("requestId") })
        assertTrue(receipts.all { JSONObject(it).getString("status") == "cancelled" })
        module.onDestroy()
        assertFalse(client.hasPendingRequest("retry-2"))
    }

    @Test fun webpageWithoutReceiptAllowsRetryAndOldReceiptCannotFinishNewAuthorization() {
        client.handleIntent(Intent())
        repeat(2) { index ->
            client.shareWebPage("web-$index", "https://example.com", "title", "", image(), WechatScene.SESSION)
            awaitSubmission(if (index == 0) 1 else 3)
            assertEquals("web-$index" to WechatStatus.REQUESTED, listener.submitted.last())
        }
        val first = WechatFactoryShadow.sent.first()
        val second = WechatFactoryShadow.sent.last()
        assertNull(store.saved)
        client.authorize("auth-after-web")
        WechatFactoryShadow.respond(SendMessageToWX.Resp().apply { transaction = first.transaction })
        assertTrue(listener.receipts.isEmpty())
        client.cancel("web-1")
        WechatFactoryShadow.respond(SendMessageToWX.Resp().apply { transaction = second.transaction })
        assertTrue(listener.receipts.isEmpty())
        assertTrue(client.hasPendingRequest("auth-after-web"))
        assertEquals("auth-after-web", store.saved?.requestId)
    }

    @Test fun transfersWithoutReceiptsDoNotBlockOrStealNewAuthorization() {
        client.handleIntent(Intent())
        client.openMerchantTransfer("first", "merchant", "app-id", "package")
        val first = WechatFactoryShadow.sent.last()
        client.openMerchantTransfer("second", "merchant", "app-id", "package")
        assertEquals(listOf("first" to WechatStatus.REQUESTED, "first" to WechatStatus.CANCELLED, "second" to WechatStatus.REQUESTED), listener.submitted)
        assertNull(store.saved)
        client.authorize("next-auth")
        assertEquals("next-auth" to WechatStatus.REQUESTED, listener.submitted.last())
        WechatFactoryShadow.respond(WXOpenBusinessView.Resp().apply {
            transaction = first.transaction; businessType = "requestMerchantTransfer"; extMsg = "{}"
        })
        assertTrue(listener.receipts.isEmpty())
        assertEquals("next-auth", store.saved?.requestId)
        client.cancel("second")
        assertEquals("second" to WechatStatus.CANCELLED, listener.submitted.last())
        assertTrue(client.hasPendingRequest("next-auth"))
        assertEquals("next-auth", store.saved?.requestId)
    }

    @Test fun transferPayloadStatesFollowTheNativeParseBoundaryWithoutClaimingOwnership() {
        val diagnostics = mutableListOf<WechatTransferDiagnostic>()
        client.transferDiagnostics = { diagnostics += it }
        client.openMerchantTransfer("current", "merchant", "app-id", "package")
        val samples = listOf(
            null to WechatTransferPagePayloadState.MISSING,
            "{}" to WechatTransferPagePayloadState.MISSING,
            "not json" to WechatTransferPagePayloadState.PARSE_FAILED,
            "[]" to WechatTransferPagePayloadState.PARSE_FAILED,
            "" to WechatTransferPagePayloadState.PARSE_FAILED,
            """{"result":null}""" to WechatTransferPagePayloadState.UNKNOWN,
            """{"result":7}""" to WechatTransferPagePayloadState.UNKNOWN,
            """{"result":"private future value"}""" to WechatTransferPagePayloadState.UNKNOWN,
            """{"result":""}""" to WechatTransferPagePayloadState.UNKNOWN,
            """{"result":"success"}""" to WechatTransferPagePayloadState.RECOGNIZED,
            """{"result":"fail"}""" to WechatTransferPagePayloadState.RECOGNIZED,
            """{"result":"cancel"}""" to WechatTransferPagePayloadState.RECOGNIZED,
        )
        for ((payload, expected) in samples) {
            WechatFactoryShadow.response = WXOpenBusinessView.Resp().apply {
                transaction = "unmatched"; businessType = "requestMerchantTransfer"; extMsg = payload
            }
            assertTrue(client.handleIntent(Intent()))
            assertEquals(expected, diagnostics.last { it.phase == "callback" }.pagePayloadState)
            assertFalse(diagnostics.last { it.phase == "callback" }.transactionMatched!!)
            assertTrue(client.hasPendingRequest("current"))
        }
        assertTrue(listener.receipts.isEmpty())
    }

    @Test fun transferDiagnosticsDistinguishPreflightFromSdkRejectionAndException() {
        val events = mutableListOf<WechatTransferDiagnostic>()
        client.transferDiagnostics = { assertMain(); events.add(it) }
        WechatFactoryShadow.installed = false
        WechatFactoryShadow.supportApi = 0
        client.openMerchantTransfer("absent", "merchant", "app-id", "package")
        WechatFactoryShadow.installed = true
        client.openMerchantTransfer("unsupported", "merchant", "app-id", "package")
        WechatFactoryShadow.supportApi = 0x28002d33
        WechatFactoryShadow.accepted = false
        client.openMerchantTransfer("rejected", "merchant", "app-id", "package")
        WechatFactoryShadow.sendFailure = true
        client.openMerchantTransfer("exception", "merchant", "app-id", "package")
        idle()
        assertEquals(listOf(
            WechatTransferDiagnostic("preflight", "absent", "not_installed"),
            WechatTransferDiagnostic("preflight", "unsupported", "unsupported", supportApi = 0),
            WechatTransferDiagnostic("submission", "rejected", "send_rejected", sdkAccepted = false, supportApi = 0x28002d33, checkArgsPassed = true),
            WechatTransferDiagnostic("submission", "exception", "sdk_exception", supportApi = 0x28002d33, exceptionType = "IllegalStateException", checkArgsPassed = true),
        ), events.map { it.copy(elapsedMs = null) })
        assertTrue(events.filter { it.phase == "submission" }.all { (it.elapsedMs ?: -1) >= 0 })
        assertEquals(listOf(WechatStatus.NOT_INSTALLED, WechatStatus.UNSUPPORTED, WechatStatus.FAILED, WechatStatus.FAILED),
            listener.submitted.map { it.second })
    }

    @Test fun transferDiagnosticsObserveUnmatchedCallbackWithoutInventingBusinessReceipt() {
        val events = mutableListOf<WechatTransferDiagnostic>()
        client.transferDiagnostics = { events.add(it); error("diagnostic listener") }
        client.openMerchantTransfer("transfer", "merchant", "app-id", "package")
        val transaction = WechatFactoryShadow.sent.single().transaction
        WechatFactoryShadow.response = WXOpenBusinessView.Resp().apply {
            this.transaction = "stale"
            businessType = "requestMerchantTransfer"
            errCode = -1
            errStr = "SDK message"
            extMsg = """{"result":"fail","extra":"not part of the diagnostic"}"""
        }
        assertTrue(client.handleIntent(Intent()))
        assertTrue(listener.receipts.isEmpty())
        assertTrue(client.hasPendingRequest("transfer"))
        WechatFactoryShadow.response!!.transaction = transaction
        assertTrue(client.handleIntent(Intent()))
        assertEquals("transfer", listener.receipts.single().requestId)
        idle()
        assertEquals(listOf(
            WechatTransferDiagnostic("submission", "transfer", sdkAccepted = true, supportApi = 0x28002d33, checkArgsPassed = true),
            WechatTransferDiagnostic("callback", errorCode = -1, errorMessage = "SDK message", pageResult = "fail", transactionMatched = false, pagePayloadState = WechatTransferPagePayloadState.RECOGNIZED),
            WechatTransferDiagnostic("callback_handled", callbackHandled = true),
            WechatTransferDiagnostic("callback", "transfer", errorCode = -1, errorMessage = "SDK message", pageResult = "fail", transactionMatched = true, pagePayloadState = WechatTransferPagePayloadState.RECOGNIZED),
            WechatTransferDiagnostic("callback_handled", callbackHandled = true),
        ), events.map { it.copy(elapsedMs = null) })
        assertTrue(events.filter { it.phase == "callback_handled" }.all { (it.elapsedMs ?: -1) >= 0 })
    }

    @Test fun transferDiagnosticModuleKeepsSubmissionOwnerAfterIdRemovalAndOmitsVendorMessage() {
        val module = AndroidWechatModule(client)
        val other = AndroidWechatModule(client)
        val events = mutableListOf<JSONObject>()
        val otherEvents = mutableListOf<JSONObject>()
        val submissions = mutableListOf<String>()
        val listen = """{"transferDiagnostics":true}"""
        module.call("listen", listen) { events += JSONObject(it as String) }
        other.call("listen", listen) { otherEvents += JSONObject(it as String) }
        fun transfer(id: String) {
            val params = JSONObject().put("requestId", id).put("merchantId", "merchant").put("appId", "app-id").put("packageValue", "package")
            module.call("transfer", params.toString()) { submissions += JSONObject(it as String).getString("status") }
        }
        WechatFactoryShadow.supportApi = 0
        transfer("unsupported")
        WechatFactoryShadow.supportApi = 0x28002d33
        WechatFactoryShadow.accepted = false
        transfer("rejected")
        WechatFactoryShadow.accepted = true
        transfer("accepted")
        idle()
        assertEquals(listOf("unsupported", "failed", "requested"), submissions)
        assertTrue(otherEvents.isEmpty())
        assertEquals(listOf("preflight", "submission", "submission"), events.map { it.getString("stage") })
        assertEquals(listOf("unsupported", "rejected", "accepted"), events.map { it.getString("requestId") })
        assertTrue(events.all { it.getString("event") == "transfer_diagnostic" && it.getString("platform") == "android" })
        assertFalse(events[0].has("sdkAccepted"))
        assertFalse(events[1].getBoolean("sdkAccepted"))
        assertTrue(events[2].getBoolean("sdkAccepted"))
        assertTrue(events[2].getBoolean("checkArgsPassed"))
        assertTrue(events[2].getLong("elapsedMs") >= 0L)

        WechatFactoryShadow.response = WXOpenBusinessView.Resp().apply {
            transaction = WechatFactoryShadow.sent.last().transaction
            businessType = "requestMerchantTransfer"
            errCode = -2
            errStr = "private SDK message"
            extMsg = """{"result":"cancel","extra":"private SDK data"}"""
        }
        assertTrue(client.handleIntent(Intent()))
        idle()
        val callback = events.single { it.optString("stage") == "callback" }
        assertEquals("accepted", callback.getString("requestId"))
        assertEquals("cancel", callback.getString("pageResult"))
        assertEquals("RECOGNIZED", callback.getString("pagePayloadState"))
        assertEquals(-2, callback.getInt("errorCode"))
        assertTrue(callback.getBoolean("transactionMatched"))
        assertFalse(callback.has("errorMessage"))
        assertFalse(callback.has("extMsg"))
        assertFalse(callback.has("transaction"))
        assertTrue(otherEvents.isEmpty())
        assertEquals("accepted", events.single { it.optString("kind") == "merchant_transfer" }.getString("requestId"))
    }

    @Test fun queuedTransferDiagnosticCannotMoveToReplacementModuleListener() {
        val module = AndroidWechatModule(client)
        val first = mutableListOf<JSONObject>()
        val replacement = mutableListOf<JSONObject>()
        val listen = """{"transferDiagnostics":true}"""
        module.call("listen", listen) { first += JSONObject(it as String) }
        val request = """{"requestId":"transfer","merchantId":"merchant","appId":"app-id","packageValue":"package"}"""
        module.call("transfer", request) { }
        module.call("listen", listen) { replacement += JSONObject(it as String) }
        idle()
        assertTrue(first.isEmpty())
        assertTrue(replacement.isEmpty())
    }

    @Test fun backgroundTransferAndCancelAreSerialized() {
        background { client.openMerchantTransfer("transfer", "merchant", "app-id", "package") }
        idle()
        assertTrue(WechatFactoryShadow.sent.single() is WXOpenBusinessView.Req)
        assertEquals(listOf("transfer" to WechatStatus.REQUESTED), listener.submitted)
        background { client.cancel("transfer") }
        assertNull(store.saved, "已受理转账不再持久占用发送槽")
        idle()
        assertNull(store.saved)
        assertEquals("transfer" to WechatStatus.CANCELLED, listener.submitted.last())
        client.cancel("unknown")
        assertEquals(2, listener.submitted.size)
    }

    @Test fun mainCancelOvertakesQueuedAuthorizationWithoutOpeningWechatAndIdCannotBeReused() {
        background { client.authorize("queued") }
        client.cancel("queued")
        assertEquals(listOf("queued" to WechatStatus.CANCELLED), listener.submitted)
        idle()
        assertTrue(WechatFactoryShadow.sent.isEmpty())
        assertEquals(1, store.loads)
        client.authorize("queued")
        assertEquals("queued" to WechatStatus.INVALID_CONTENT, listener.submitted.last())
        assertTrue(WechatFactoryShadow.sent.isEmpty())
    }

    @Test fun queuedSubmissionAndLateReceiptCannotMoveToNewListenerOwner() {
        background { client.authorize("old") }
        client.detach()
        val next = RecordingListener()
        client.attach(next)
        idle()
        assertTrue(listener.submitted.isEmpty())
        assertTrue(next.submitted.isEmpty())
        WechatFactoryShadow.respond(authResponse())
        assertTrue(next.receipts.isEmpty())
        client.authorize("new")
        assertEquals(listOf("new" to WechatStatus.REQUESTED), next.submitted)
    }

    @Test fun detachedReceiptReturnsOnlyToSameListenerOnLateAttach() {
        client.authorize("owned")
        val response = authResponse()
        background { client.detach() }
        idle()
        WechatFactoryShadow.respond(response)
        val next = RecordingListener()
        client.attach(next)
        assertTrue(next.receipts.isEmpty())
        background { client.attach(listener) }
        idle()
        assertEquals("owned", listener.receipts.single().requestId)
        client.detach()
        client.attach(listener)
        assertEquals(1, listener.receipts.size)
    }

    @Test fun backgroundAttachDetachCannotOverrideLaterMainAttach() {
        val stale = RecordingListener()
        background { client.detach(); client.attach(stale) }
        val latest = RecordingListener()
        client.attach(latest)
        idle()
        client.authorize("owner")
        assertTrue(stale.submitted.isEmpty())
        assertEquals("owner" to WechatStatus.REQUESTED, latest.submitted.single())
    }

    @Test fun unownedReceiptIsBufferedForLateListenerAndRestorationLoadsOnMain() {
        background { client = AndroidWechatClient(RuntimeEnvironment.getApplication(), "app-id", store = store); client.authorize("late") }
        idle()
        WechatFactoryShadow.respond(authResponse())
        assertNull(store.saved)
        background { client.attach(listener) }
        assertTrue(listener.receipts.isEmpty())
        idle()
        assertEquals("late", listener.receipts.single().requestId)
        client.detach()
        val restored = WechatPendingRequest("restored", "trusted-token", WechatKind.AUTHORIZATION, "trusted-state")
        store.saved = restored
        background { client = AndroidWechatClient(RuntimeEnvironment.getApplication(), "app-id", listener, store) }
        assertEquals(1, store.loads)
        WechatFactoryShadow.response = SendAuth.Resp().apply { transaction = restored.transaction; state = restored.state; code = "restored-code" }
        background { client.handleIntent(Intent()) {} }
        idle()
        assertEquals(2, store.loads)
        assertEquals(2, WechatFactoryShadow.registrations)
        client.handleIntent(Intent())
        assertEquals(2, WechatFactoryShadow.registrations)
        assertEquals("restored", listener.receipts.last().requestId)
    }

    @Test fun coldCallbackRegistersOnceAndReportsRealResultEvenIfRegistrationReturnsFalse() {
        WechatFactoryShadow.registrationAccepted = false
        var result: Result<Boolean>? = null
        background { client.handleIntent(Intent()) { result = it } }
        idle()
        assertEquals(true, result?.getOrThrow())
        assertEquals(1, WechatFactoryShadow.registrations)
        client.handleIntent(Intent())
        assertEquals(1, WechatFactoryShadow.registrations)
    }

    @Test fun queuedCancellationSurvivesStoreLoadFailureWithoutFalseTerminal() {
        store.failLoad = true
        background { client.authorize("queued") }
        client.cancel("queued")
        assertTrue(listener.submitted.isEmpty())
        store.failLoad = false
        idle()
        assertTrue(WechatFactoryShadow.sent.isEmpty())
        assertTrue(listener.submitted.isEmpty())
        client.authorize("queued")
        assertEquals("queued" to WechatStatus.INVALID_CONTENT, listener.submitted.single())
    }

    @Test fun invalidQueuedIdCannotBecomeFalseCancellation() {
        background { client.authorize("") }
        client.cancel("")
        idle()
        assertEquals(listOf("" to WechatStatus.INVALID_CONTENT), listener.submitted)
        assertTrue(WechatFactoryShadow.sent.isEmpty())
    }

    @Test fun cancelRestoredIdAlsoSuppressesQueuedDuplicate() {
        store.saved = WechatPendingRequest("restored", "token", WechatKind.SHARE)
        background { client = AndroidWechatClient(RuntimeEnvironment.getApplication(), "app-id", listener, store); client.authorize("restored") }
        client.cancel("restored")
        assertNull(store.saved)
        idle()
        assertEquals(listOf("restored" to WechatStatus.CANCELLED), listener.submitted)
        assertTrue(WechatFactoryShadow.sent.isEmpty())
    }

    @Test fun storageClearFailureKeepsOwnerAndPendingWithoutFalseCancellation() {
        client.authorize("pending")
        store.failClear = true
        background { client.cancel("pending") }
        idle()
        assertEquals(listOf("pending" to WechatStatus.REQUESTED), listener.submitted)
        assertEquals("pending", store.saved?.requestId)
        store.failSave = true
        client.authorize("other")
        assertEquals("other" to WechatStatus.FAILED, listener.submitted.last())
        WechatFactoryShadow.respond(authResponse())
        assertTrue(listener.receipts.isEmpty())
        store.failClear = false
        WechatFactoryShadow.respond(authResponse())
        assertEquals("pending", listener.receipts.single().requestId)
    }

    @Test fun backgroundImageAndWebShareSnapshotBytesAndFinishOnMain() {
        val bytes = image()
        background { client.shareImage("image", bytes, WechatScene.SESSION) }
        bytes.fill(0)
        awaitSubmission()
        val request = WechatFactoryShadow.sent.single() as SendMessageToWX.Req
        assertTrue((request.message.mediaObject as WXImageObject).imageData.any { it != 0.toByte() })
        assertEquals("image" to WechatStatus.REQUESTED, listener.submitted.last())
        val thumb = image()
        background { client.shareWebPage("web", "https://example.com", "title", "description", thumb, WechatScene.SESSION) }
        thumb.fill(0)
        awaitSubmission(2)
        assertEquals("web" to WechatStatus.REQUESTED, listener.submitted.last())
        assertEquals(2, WechatFactoryShadow.sent.size)
    }

    @Test fun acceptedImagesAllowRepeatsAndLateImageReceiptCannotConsumeNextOperation() {
        repeat(3) { index ->
            client.shareImage("repeat-$index", image(), WechatScene.SESSION)
            awaitSubmission(index + 1)
            assertEquals("repeat-$index" to WechatStatus.REQUESTED, listener.submitted.last())
            assertNull(store.saved)
            assertFalse(client.hasPendingRequest("repeat-$index"))
        }
        val imageTransaction = WechatFactoryShadow.sent.first().transaction
        client.handleIntent(Intent())
        val oldReceipt = SendMessageToWX.Resp().apply { transaction = imageTransaction; errCode = 0 }
        client.shareWebPage("web-next", "https://example.com", "title", "description", image(), WechatScene.SESSION)
        awaitSubmission(4)
        val webTransaction = WechatFactoryShadow.sent.last().transaction
        WechatFactoryShadow.respond(oldReceipt)
        assertTrue(listener.receipts.isEmpty())
        assertTrue(client.hasPendingRequest("web-next"))
        WechatFactoryShadow.respond(SendMessageToWX.Resp().apply { transaction = webTransaction; errCode = 0 })
        assertEquals("web-next", listener.receipts.single().requestId)
        client.authorize("auth-next")
        WechatFactoryShadow.respond(oldReceipt)
        assertTrue(client.hasPendingRequest("auth-next"))
        client.cancel("auth-next")
        client.openMerchantTransfer("transfer-next", "merchant", "app-id", "package")
        WechatFactoryShadow.respond(oldReceipt)
        assertTrue(client.hasPendingRequest("transfer-next"))
    }

    @Test fun imageModuleReleasesRendererOwnerOnAcceptance() {
        val module = AndroidWechatModule(client)
        val submissions = mutableListOf<String>()
        module.call("listen", "{}", {})
        val encoded = android.util.Base64.encodeToString(image(), android.util.Base64.NO_WRAP)
        module.call("image", JSONObject().put("requestId", "module-image").put("data", encoded).put("scene", "session").toString()) {
            submissions.add(JSONObject(it as String).getString("status"))
        }
        finishImages(); idle()
        assertEquals(listOf("requested"), submissions)
        assertFalse(client.hasModuleOwner("module-image"))
        module.onDestroy()
    }

    @Test fun specifiedContactAtMinimumVersionKeepsRecipientAndSenderSeparate() {
        WechatFactoryShadow.supportApi = Build.SEND_TO_SPECIFIED_CONTACT_SDK_INT
        client.shareImage("targeted", image(), WechatScene.SESSION, "recipient-id", "sender-id")
        awaitSubmission()
        val request = WechatFactoryShadow.sent.single() as SendMessageToWX.Req
        assertEquals(SendMessageToWX.Req.WXSceneSpecifiedContact, request.scene)
        assertEquals("recipient-id", request.userOpenId)
        assertEquals("sender-id", request.openId)
        assertTrue(request.checkArgs())
        assertEquals(listOf("targeted" to WechatStatus.REQUESTED), listener.submitted)
        assertTrue(listener.receipts.isEmpty())
    }

    @Test fun specifiedContactBelowMinimumVersionDoesNotSendOrFallBack() {
        WechatFactoryShadow.supportApi = Build.SEND_TO_SPECIFIED_CONTACT_SDK_INT - 1
        client.shareImage("old-client", image(), WechatScene.SESSION, "recipient-id", "sender-id")
        awaitSubmission()
        assertEquals(listOf("old-client" to WechatStatus.UNSUPPORTED), listener.submitted)
        assertTrue(WechatFactoryShadow.sent.isEmpty())
        assertNull(store.saved)
        assertTrue(listener.receipts.isEmpty())
    }

    @Test fun specifiedContactWithoutSenderNeverUsesRecipientAsSender() {
        for ((index, sender) in listOf(null, "", " ").withIndex()) {
            client.shareImage("missing-sender-$index", image(), WechatScene.SESSION, "recipient-id", sender)
            awaitSubmission(index + 1)
            assertEquals("missing-sender-$index" to WechatStatus.UNSUPPORTED, listener.submitted.last())
            assertNull(store.saved)
        }
        assertTrue(WechatFactoryShadow.sent.isEmpty())
    }

    @Test fun specifiedContactRejectsBlankRecipientAndTimeline() {
        val inputs = listOf("" to WechatScene.SESSION, " " to WechatScene.SESSION, "recipient-id" to WechatScene.TIMELINE)
        for ((index, input) in inputs.withIndex()) {
            client.shareImage("invalid-target-$index", image(), input.second, input.first, "sender-id")
            awaitSubmission(index + 1)
            assertEquals("invalid-target-$index" to WechatStatus.INVALID_CONTENT, listener.submitted.last())
            assertNull(store.saved)
        }
        assertTrue(WechatFactoryShadow.sent.isEmpty())
    }

    @Test fun ordinaryImageScenesDoNotCarrySenderOrRecipient() {
        for ((index, scene) in listOf(WechatScene.SESSION, WechatScene.TIMELINE).withIndex()) {
            val id = "ordinary-$index"
            client.shareImage(id, image(), scene, senderOpenId = "sender-id")
            awaitSubmission(index + 1)
            val request = WechatFactoryShadow.sent.last() as SendMessageToWX.Req
            assertEquals(if (scene == WechatScene.SESSION) SendMessageToWX.Req.WXSceneSession else SendMessageToWX.Req.WXSceneTimeline, request.scene)
            assertNull(request.userOpenId)
            assertNull(request.openId)
            assertEquals(id to WechatStatus.REQUESTED, listener.submitted.last())
        }
        assertEquals(2, WechatFactoryShadow.sent.size)
    }

    @Test fun specifiedContactSdkRejectionClearsPendingWithoutRequested() {
        WechatFactoryShadow.accepted = false
        client.shareImage("targeted-rejected", image(), WechatScene.SESSION, "recipient-id", "sender-id")
        awaitSubmission()
        assertEquals(1, WechatFactoryShadow.sent.size)
        assertEquals(listOf("targeted-rejected" to WechatStatus.FAILED), listener.submitted)
        assertNull(store.saved)
        assertTrue(listener.receipts.isEmpty())
    }

    @Test fun cancelImageWorkPreventsLateSdkSend() {
        background { client.shareImage("image", image(), WechatScene.SESSION) }
        // 只启动入队工作；图像结果即使已经排队，也不允许越过 Main cancel。
        shadowOf(Looper.getMainLooper()).runOneTask()
        client.cancel("image")
        assertEquals("image" to WechatStatus.CANCELLED, listener.submitted.last())
        finishImages()
        idle()
        assertTrue(WechatFactoryShadow.sent.isEmpty())
    }

    @Test fun rendererReceiverKeepsRealSubmissionAndSdkReceiptSeparate() {
        val module = AndroidWechatModule(client)
        val receipts = mutableListOf<JSONObject>(); val submitted = mutableListOf<String>()
        module.call("listen", "{}") { receipts += JSONObject(it as String) }
        background { module.call("authorize", "{\"requestId\":\"renderer\"}") { submitted += JSONObject(it as String).getString("status") } }
        assertTrue(submitted.isEmpty()); idle()
        assertEquals(listOf("requested"), submitted); assertTrue(receipts.isEmpty())
        WechatFactoryShadow.respond(authResponse())
        assertEquals("renderer", receipts.single().getString("requestId"))
        assertEquals("VERIFIED", receipts.single().getString("attribution"))
        assertEquals("renderer", listener.receipts.single().requestId)
        module.onDestroy()
    }
    @Test fun anotherRendererCannotTakeOwnedIdOrReceiveOldCallback() {
        val old = AndroidWechatModule(client); val next = AndroidWechatModule(client)
        val oldReplies = mutableListOf<String>(); val nextReplies = mutableListOf<String>(); var nextReceipts = 0
        old.call("listen", "{}", {})
        old.call("authorize", "{\"requestId\":\"owned\"}") { oldReplies += JSONObject(it as String).getString("status") }
        next.call("listen", "{\"restoredRequestId\":\"owned\"}") { nextReceipts++ }
        next.call("authorize", "{\"requestId\":\"owned\"}") { nextReplies += JSONObject(it as String).getString("status") }
        assertEquals(listOf("requested"), oldReplies); assertEquals(listOf("busy"), nextReplies)
        store.failClear = true
        val response = authResponse()
        old.onDestroy()
        store.failClear = false
        WechatFactoryShadow.respond(response)
        assertEquals(0, nextReceipts); assertEquals(listOf("requested"), oldReplies)
        next.onDestroy()
    }
    @Test fun receiverCancelFailureRetainsOwnerAndAckDoesNotFakeOriginalFailure() {
        val module = AndroidWechatModule(client); val receipts = mutableListOf<JSONObject>(); val ack = mutableListOf<String>(); val submitted = mutableListOf<String>()
        module.call("listen", "{}") { receipts += JSONObject(it as String) }
        module.call("authorize", "{\"requestId\":\"cancel-module\"}") { submitted += JSONObject(it as String).getString("status") }
        store.failClear = true
        module.call("cancel", "{\"requestId\":\"cancel-module\"}") { ack += JSONObject(it as String).getString("status") }
        assertEquals(listOf("failed"), ack); assertEquals(listOf("requested"), submitted)
        store.failClear = false
        WechatFactoryShadow.respond(authResponse())
        assertEquals("cancel-module", receipts.single().getString("requestId"))
        module.call("cancel", "{\"requestId\":\"cancel-module\"}") { ack += JSONObject(it as String).getString("status") }
        assertEquals(listOf("failed", "no_pending"), ack)
        module.onDestroy()
    }
    @Test fun moduleReceiptWithoutHostListenerIsNotBufferedForAnotherRenderer() {
        client = AndroidWechatClient(RuntimeEnvironment.getApplication(), "app-id", store = store)
        val module = AndroidWechatModule(client); var receipts = 0
        module.call("listen", "{}") { receipts++ }
        module.call("authorize", "{\"requestId\":\"once-module\"}", {})
        WechatFactoryShadow.respond(authResponse())
        assertEquals(1, receipts)
        assertFalse(client.canResume("once-module"))
        val next = AndroidWechatModule(client)
        next.call("listen", "{\"restoredRequestId\":\"once-module\"}") { receipts++ }
        assertEquals(1, receipts)
        module.onDestroy(); next.onDestroy()
    }

    @Test fun receiverRestoresOnlyTrustedPendingAndDestroySuppressesQueuedSend() {
        store.saved = WechatPendingRequest("trusted-module", "token", WechatKind.AUTHORIZATION, "state")
        client = AndroidWechatClient(RuntimeEnvironment.getApplication(), "app-id", listener, store)
        val module = AndroidWechatModule(client); val receipts = mutableListOf<JSONObject>()
        module.call("listen", "{\"restoredRequestId\":\"trusted-module\"}") { receipts += JSONObject(it as String) }
        client.handleIntent(Intent())
        WechatFactoryShadow.respond(SendAuth.Resp().apply { transaction = "token"; state = "state"; code = "code"; errCode = 0 })
        assertEquals("trusted-module", receipts.single().getString("requestId"))
        module.onDestroy()
        val queued = AndroidWechatModule(client)
        background { queued.call("listen", "{}", {}); queued.call("authorize", "{\"requestId\":\"queued-module\"}", {}); queued.onDestroy() }
        idle(); assertTrue(WechatFactoryShadow.sent.isEmpty())
    }

    @Test fun loginShareAndTransferSubmitIndependentlyWhileImageWorkIsRunning() {
        client.shareImage("image-parallel", image(), WechatScene.SESSION)
        client.authorize("auth-parallel")
        client.openMerchantTransfer("transfer-parallel", "merchant", "app", "package")
        awaitSubmission(3)
        assertTrue(listener.submitted.all { it.second == WechatStatus.REQUESTED })
        assertEquals(3, WechatFactoryShadow.sent.size)
        assertEquals("auth-parallel", store.saved?.requestId)
        assertTrue(client.hasPendingRequest("transfer-parallel"))
        assertFalse(client.hasPendingRequest("image-parallel"))
    }

    @Test fun retryAuthorizationReplacesOnlyItsOwnRoundAndRejectsOldReceipt() {
        client.authorize("old-auth")
        val old = authResponse()
        client.openMerchantTransfer("transfer-current", "merchant", "app", "package")
        client.authorize("new-auth")
        client.cancel("old-auth")
        WechatFactoryShadow.respond(old)
        assertTrue(listener.receipts.isEmpty())
        assertEquals("new-auth", store.saved?.requestId)
        assertTrue(client.hasPendingRequest("transfer-current"))
        WechatFactoryShadow.respond(authResponse())
        assertEquals("new-auth", listener.receipts.single().requestId)
        assertNull(store.saved)
        assertTrue(client.hasPendingRequest("transfer-current"))
    }

    @Test fun replacementCallbackCanStartThirdRoundWithoutSendingSecond() {
        client.attach(object : WechatListener {
            override fun onSubmitted(requestId: String, status: WechatStatus) {
                if (requestId == "first" && status == WechatStatus.CANCELLED) client.authorize("third")
            }
            override fun onReceipt(receipt: WechatReceipt) = Unit
        })
        client.authorize("first")
        client.authorize("second")
        assertEquals(2, WechatFactoryShadow.sent.size)
        assertEquals("third", store.saved?.requestId)
        assertFalse(client.hasPendingRequest("second"))
        assertTrue(client.hasPendingRequest("third"))
    }

    private fun authResponse(): SendAuth.Resp {
        client.handleIntent(Intent())
        val req = WechatFactoryShadow.sent.last { it is SendAuth.Req } as SendAuth.Req
        return SendAuth.Resp().apply { transaction = req.transaction; state = req.state; code = "server-code" }
    }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun background(action: () -> Unit) {
        var failure: Throwable? = null
        thread { try { action() } catch (error: Throwable) { failure = error } }.join()
        failure?.let { throw it }
    }
    private fun image(): ByteArray {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it); bitmap.recycle() }.toByteArray()
    }
    private fun finishImages() {
        // 等真实 imageExecutor 完成，不替换生产缩略图路径。
        val field = AndroidWechatClient::class.java.getDeclaredField("images").apply { isAccessible = true }
        val executor = field.get(client) as java.util.concurrent.ExecutorService
        executor.submit {}.get(5, TimeUnit.SECONDS)
    }
    private fun awaitSubmission(count: Int = 1) { idle(); finishImages(); idle(); assertEquals(count, listener.submitted.size) }
}

private fun assertMain() = assertEquals(Looper.getMainLooper(), Looper.myLooper())
private class RecordingListener : WechatListener {
    val submitted = mutableListOf<Pair<String, WechatStatus>>()
    val receipts = mutableListOf<WechatReceipt>()
    override fun onSubmitted(requestId: String, status: WechatStatus) { assertMain(); submitted.add(requestId to status) }
    override fun onReceipt(receipt: WechatReceipt) { assertMain(); receipts.add(receipt) }
}
private class MainStore : WechatRequestStore {
    var loads = 0
    var saved: WechatPendingRequest? = null
    var failClear = false
    var failSave = false
    var failLoad = false
    override fun load(): WechatPendingRequest? { assertMain(); loads++; if (failLoad) error("load failed"); return saved }
    override fun save(request: WechatPendingRequest?) { assertMain(); if (request == null && failClear || request != null && failSave) error("save failed"); saved = request }
}

@Implements(value = WXAPIFactory::class, isInAndroidSdk = false)
class WechatFactoryShadow {
    companion object {
        var created = 0
        var registrations = 0
        var registrationAccepted = true
        var handled = true
        var accepted = true
        var installed = true
        var supportApi = 0x28002d33
        var handleFailure = false
        var sendFailure = false
        var response: BaseResp? = null
        private var handler: IWXAPIEventHandler? = null
        val sent = mutableListOf<BaseReq>()
        fun reset() {
            created = 0; registrations = 0; registrationAccepted = true; handled = true; accepted = true; installed = true
            supportApi = 0x28002d33; handleFailure = false; sendFailure = false; response = null; handler = null; sent.clear()
        }
        fun respond(resp: BaseResp) { requireNotNull(handler).onResp(resp) }
        @JvmStatic @Implementation
        fun createWXAPI(context: Context, appId: String, checkSignature: Boolean): IWXAPI {
            assertMain(); created++
            return Proxy.newProxyInstance(IWXAPI::class.java.classLoader, arrayOf(IWXAPI::class.java)) { _, method, args ->
                assertMain()
                when (method.name) {
                    "registerApp" -> { registrations++; registrationAccepted }
                    "isWXAppInstalled" -> installed
                    "getWXAppSupportAPI" -> supportApi
                    "sendReq" -> { if (sendFailure) error("SDK send failed"); sent.add(args!![0] as BaseReq); accepted }
                    "handleIntent" -> { if (handleFailure) error("SDK handler failed"); handler = args!![1] as IWXAPIEventHandler; response?.let { handler!!.onResp(it) }; handled }
                    else -> error("Unexpected SDK call: ${method.name}")
                }
            } as IWXAPI
        }
    }
}
