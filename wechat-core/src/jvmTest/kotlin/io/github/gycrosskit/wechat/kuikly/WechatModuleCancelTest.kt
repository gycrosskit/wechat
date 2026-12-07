package io.github.gycrosskit.wechat.kuikly

import com.tencent.kuikly.core.nvi.serialization.json.JSONObject
import io.github.gycrosskit.wechat.*
import kotlin.test.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class WechatModuleCancelTest {
    private class Listener : WechatListener {
        val submitted = mutableListOf<Pair<String, WechatStatus>>()
        val receipts = mutableListOf<WechatReceipt>()
        override fun onSubmitted(requestId: String, status: WechatStatus) { submitted += requestId to status }
        override fun onReceipt(receipt: WechatReceipt) { receipts += receipt }
    }
    private fun status(value: String) = JSONObject().apply { put("status", value) }
    private fun receipt(id: String) = JSONObject().apply {
        put("requestId", id); put("kind", "authorization"); put("errorCode", 0); put("authorizationCode", "code")
    }

    @Test fun transferDiagnosticsPreserveMissingValuesAndStaySeparateFromBusinessReceipts() = runBlocking {
        val module = WechatModule()
        val listener = Listener()
        val diagnostics = mutableListOf<WechatTransferDiagnosticEvent>()
        module.transferDiagnostics = { diagnostics += it }
        module.attach(listener)
        val listen = module.calls.first()
        assertTrue(listen.params.toString().contains("transferDiagnostics=true"))
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            module.awaitSubmission("original", WechatKind.MERCHANT_TRANSFER) {
                openMerchantTransfer("original", "merchant", "app", "package")
            }
        }
        val submit = module.calls.last()
        fun event(platform: String, stage: String) = JSONObject().apply {
            put("event", "transfer_diagnostic")
            put("platform", platform)
            put("stage", stage)
            put("requestId", "original")
        }
        listen.deliver(event("android", "preflight").apply {
            put("reason", "unsupported")
            put("supportApi", 100)
        })
        listen.deliver(event("android", "submission").apply {
            put("reason", "send_rejected")
            put("checkArgsPassed", true)
            put("sdkAccepted", false)
            put("elapsedMs", 0)
        })
        listen.deliver(event("ios", "callback").apply {
            put("transactionMatched", true)
            put("errorCode", 0)
            put("pageResult", "cancel")
        })
        listen.deliver(event("ohos", "callback").apply {
            put("transactionMatched", true)
            put("errorCode", -1)
            put("pageResult", "fail")
        })
        assertFalse(waiting.isCompleted)
        assertTrue(listener.receipts.isEmpty())
        assertNull(diagnostics[0].sdkAccepted)
        assertEquals(100, diagnostics[0].supportApi)
        assertEquals(false, diagnostics[1].sdkAccepted)
        assertEquals(true, diagnostics[1].checkArgsPassed)
        assertEquals(0L, diagnostics[1].elapsedMs)
        assertEquals(WechatAttribution.UNATTRIBUTED, diagnostics[2].attribution)
        assertNull(diagnostics[2].requestId)
        assertEquals("cancel", diagnostics[2].status)
        assertEquals(WechatAttribution.VERIFIED, diagnostics[3].attribution)
        assertEquals("original", diagnostics[3].requestId)
        submit.deliver(status("requested"))
        assertEquals(WechatStatus.REQUESTED, withTimeout(1_000) { waiting.await() })
        module.dispose()
        listen.deliver(event("ios", "callback"))
        assertEquals(4, diagnostics.size)
    }

    @Test fun payloadStateIsOptionalWhitelistedAndNeverCreatesBusinessReceiptOwnership() {
        val module = WechatModule(); val listener = Listener(); val events = mutableListOf<WechatTransferDiagnosticEvent>()
        module.transferDiagnostics = { events += it }; module.attach(listener)
        val transport = module.calls.first()
        fun callback(platform: String, state: String?) = JSONObject().apply {
            put("event", "transfer_diagnostic"); put("platform", platform); put("stage", "callback")
            put("requestId", "original"); put("transactionMatched", true)
            state?.let { put("pagePayloadState", it) }
        }
        for (platform in listOf("android", "ios", "ohos")) {
            for (state in WechatTransferPagePayloadState.entries) {
                transport.deliver(callback(platform, state.name))
                assertEquals(state, events.last().pagePayloadState)
                assertEquals(if (platform == "ios") WechatAttribution.UNATTRIBUTED else WechatAttribution.VERIFIED, events.last().attribution)
                assertEquals(if (platform == "ios") null else "original", events.last().requestId)
                assertNull(events.last().pageResult)
            }
            for (missing in listOf(null, "private raw", "FUTURE_STATE")) {
                transport.deliver(callback(platform, missing)); assertNull(events.last().pagePayloadState)
            }
        }
        transport.deliver(callback("android", "RECOGNIZED").apply { put("stage", "submission") })
        assertNull(events.last().pagePayloadState)
        assertTrue(listener.receipts.isEmpty()); module.dispose()
    }

    @Test fun base64ImagesCrossBridgeWithoutDecodingOrReencodingAndRespectCallerLimit() {
        val module = WechatModule(); val listener = Listener(); module.attach(listener)
        val valid = listOf("AQ==", "AQ", " A Q = = ", "data:image/png;base64,AQ==")
        for ((index, data) in valid.withIndex()) {
            module.shareImageBase64("valid-$index", data, WechatScene.SESSION, "recipient", "sender", maximumBytes = 1)
            val call = module.calls.last()
            assertEquals("image", call.method)
            assertTrue(call.params.toString().contains("data=AQ=="))
            assertTrue(call.params.toString().contains("recipientId=recipient"))
            call.deliver(status("requested"))
        }
        val calls = module.calls.size
        for (data in listOf("", "!", "A", "A=Q=", "AQ=", "AQ===", "data:image/png,AQ==", "data:" + "x".repeat(257) + ";base64,AQ==", "AQID")) {
            module.shareImageBase64("invalid-${listener.submitted.size}", data, WechatScene.SESSION, maximumBytes = 1)
            assertEquals(WechatStatus.INVALID_CONTENT, listener.submitted.last().second)
            assertEquals(calls, module.calls.size)
        }
        for (limit in listOf(0, 25 * 1024 * 1024 + 1)) {
            module.shareImageBase64("limit-$limit", "AQ==", WechatScene.SESSION, maximumBytes = limit)
            assertEquals(WechatStatus.INVALID_CONTENT, listener.submitted.last().second)
        }
        module.dispose()
    }

    @Test fun replacementControlResumesOldWaitWithoutEndingAnotherType() = runBlocking {
        val module = WechatModule(); val listener = Listener(); module.attach(listener)
        val old = async(start = CoroutineStart.UNDISPATCHED) {
            module.awaitSubmission("old", WechatKind.AUTHORIZATION) { authorize("old") }
        }
        val other = async(start = CoroutineStart.UNDISPATCHED) {
            module.awaitSubmission("other", WechatKind.MERCHANT_TRANSFER) { openMerchantTransfer("other", "m", "app", "package") }
        }
        val otherCall = module.calls.last()
        module.calls.first().deliver(status("cancelled").apply { put("requestId", "old") })
        assertEquals(WechatStatus.CANCELLED, withTimeout(1_000) { old.await() })
        assertFalse(other.isCompleted)
        otherCall.deliver(status("requested"))
        assertEquals(WechatStatus.REQUESTED, withTimeout(1_000) { other.await() })
        assertTrue(listener.receipts.isEmpty())
        module.dispose()
    }

    @Test fun replacementControlEndsOnlyOldSubmissionWithoutFakingReceipt() {
        val module = WechatModule(); val listener = Listener(); module.attach(listener)
        module.authorize("old"); module.authorize("new")
        val currentCallback = module.calls.last().callbackRef
        module.calls.first().deliver(status("cancelled").apply { put("requestId", "old") })
        assertEquals(listOf("old" to WechatStatus.CANCELLED), listener.submitted)
        assertTrue(listener.receipts.isEmpty())
        assertTrue(currentCallback in module.liveCallbacks)
        module.dispose()
    }

    @Test fun iosCandidateDoesNotBecomeVerifiedRequestId() {
        val module = WechatModule(); val listener = Listener(); module.attach(listener)
        module.calls.single().deliver(JSONObject().apply {
            put("kind", "share"); put("errorCode", 0); put("candidateRequestId", "candidate"); put("attribution", "SINGLE_PENDING")
        })
        val value = listener.receipts.single()
        assertNull(value.requestId); assertEquals("candidate", value.candidateRequestId)
        assertEquals(WechatAttribution.SINGLE_PENDING, value.attribution)
        module.dispose()
    }

    @Test fun explicitUnknownAttributionIsNeverPromotedToVerified() {
        val module = WechatModule(); val listener = Listener(); module.attach(listener)
        module.calls.single().deliver(receipt("id").apply { put("attribution", "future_unknown") })
        assertEquals(WechatAttribution.UNATTRIBUTED, listener.receipts.single().attribution)
        module.dispose()
    }

    @Test fun failedCancelRetainsSubmissionAndLateReceiptWithoutFalseTerminalStatus() {
        val module = WechatModule(); val listener = Listener(); module.attach(listener)
        val listen = module.calls.single(); module.authorize("original")
        val submit = module.calls.last(); module.cancel("original")
        module.calls.last().deliver(status("failed"))
        assertTrue(listener.submitted.isEmpty())
        assertEquals(setOf(listen.callbackRef, submit.callbackRef), module.liveCallbacks)
        submit.deliver(status("requested"))
        listen.deliver(receipt("original"))
        assertEquals(listOf("original" to WechatStatus.REQUESTED), listener.submitted)
        assertEquals("original", listener.receipts.single().requestId)
        module.cancel("original"); module.calls.last().deliver(status("no_pending"))
        assertEquals(1, listener.submitted.size)
        assertEquals(setOf(listen.callbackRef), module.liveCallbacks)
        module.dispose(); assertTrue(module.liveCallbacks.isEmpty())
    }

    @Test fun failedCancelCanRetryAndSuccessReleasesOriginalSubmission() {
        val module = WechatModule(); val listener = Listener(); module.attach(listener)
        module.authorize("retry"); module.cancel("retry")
        module.calls.last().deliver(status("failed"))
        module.cancel("retry"); module.calls.last().deliver(status("cancelled"))
        assertEquals(listOf("retry" to WechatStatus.CANCELLED), listener.submitted)
        assertEquals(1, module.liveCallbacks.size)
        module.dispose(); assertTrue(module.liveCallbacks.isEmpty())
    }

    @Test fun synchronousCancelAcksReleaseAllBranchesAndPermitRetry() {
        for (result in listOf("failed", "no_pending", "cancelled")) {
            val module = WechatModule(); val listener = Listener(); module.attach(listener)
            module.synchronousCancelStatus = result
            module.cancel("id"); module.cancel("id")
            assertEquals(2, module.calls.count { it.method == "cancel" })
            assertEquals(1, module.liveCallbacks.size)
            assertEquals(if (result == "cancelled") 2 else 0, listener.submitted.size)
            module.dispose(); assertTrue(module.liveCallbacks.isEmpty())
        }
    }

    @Test fun disposeReleasesQueuedAckAndIgnoresItsLateClosure() {
        val module = WechatModule(); val listener = Listener(); module.attach(listener)
        module.authorize("destroyed"); module.cancel("destroyed")
        val queued = module.calls.last(); module.dispose()
        assertTrue(module.liveCallbacks.isEmpty())
        queued.deliver(status("cancelled"))
        module.cancel("destroyed")
        assertTrue(listener.submitted.isEmpty())
        assertTrue(module.liveCallbacks.isEmpty())
        assertEquals(1, module.calls.count { it.method == "cancel" })
    }

    @Test fun pendingSubmissionAckPreservesReceiptOwnerWithoutFailedTerminal() {
        val module = WechatModule(); val listener = Listener(); module.attach(listener)
        val listen = module.calls.single(); module.authorize("pending")
        module.calls.last().deliver(status("pending"))
        assertTrue(listener.submitted.isEmpty())
        assertEquals(setOf(listen.callbackRef), module.liveCallbacks)
        listen.deliver(receipt("pending"))
        assertEquals("pending", listener.receipts.single().requestId)
        module.dispose(); assertTrue(module.liveCallbacks.isEmpty())
    }
}
