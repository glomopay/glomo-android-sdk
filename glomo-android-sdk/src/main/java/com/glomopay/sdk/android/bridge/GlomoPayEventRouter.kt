package com.glomopay.sdk.android.bridge

import com.glomopay.sdk.android.ConfigManager
import com.glomopay.sdk.android.GlomoCheckoutClosedEvent
import com.glomopay.sdk.android.GlomoCheckoutCloseReasons
import com.glomopay.sdk.android.GlomoCheckoutStageChangedEvent
import com.glomopay.sdk.android.GlomoPayPayload
import com.glomopay.sdk.android.GlomoPayResult
import com.glomopay.sdk.android.GlomoPayListener
import com.glomopay.sdk.android.SdkError
import com.glomopay.sdk.android.SdkErrorType
import com.glomopay.sdk.android.TerminationSource
import com.glomopay.sdk.android.analytics.CheckoutAnalytics
import com.glomopay.sdk.android.analytics.CheckoutFailure
import com.glomopay.sdk.android.analytics.CloseTrigger
import com.glomopay.sdk.android.analytics.NoOpAnalyticsTracker
import com.glomopay.sdk.android.analytics.PaymentEvent
import com.glomopay.sdk.android.carousel.EducationCarouselContract
import com.glomopay.sdk.android.monitoring.NoOpSdkErrorReporter
import com.glomopay.sdk.android.monitoring.SdkErrorReporter
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

internal class GlomoPayEventRouter(
    listener: GlomoPayListener?,
    private val devMode: Boolean,
    private val onComplete: (GlomoPayResult) -> Unit,
    private val onWindowOpen: (String) -> Unit = {},
    private val onWindowClose: () -> Unit = {},
    private val analytics: CheckoutAnalytics = CheckoutAnalytics(NoOpAnalyticsTracker),
    private val errorReporter: SdkErrorReporter = NoOpSdkErrorReporter,
    private val onBridgeReady: () -> Unit = {},
    private val onDependenciesFailed: () -> Unit = {},
    private val trustedOrigins: Set<String> = emptySet(),
) {
    private val listener = listener?.let { com.glomopay.sdk.android.GuardedGlomoPayListener(it, errorReporter) }
    private val terminalDelivered = AtomicBoolean(false)

    /** Recognised stages only: the close the SDK writes is built from this one's envelope. */
    @Volatile
    private var lastRecognisedStage: GlomoCheckoutStageChangedEvent? = null

    /** Every delivered stage, not only recognised ones: v1 adds stages this version will not know. */
    @Volatile
    private var lastPosition: CheckoutPosition? = null

    private val closedDelivered = AtomicBoolean(false)

    /**
     * The Activity is finishing and nothing survives it. It finishes on every ending, so anything
     * the page sends after one is dropped - including a `failed` stage posted after the failure.
     */
    private val stopped = AtomicBoolean(false)

    fun stop() {
        stopped.set(true)
        terminalDelivered.set(true)
    }

    /**
     * The bridge boundary: everything a WebView can reach arrives here.
     *
     * [sender] is the WebView's own attribution when the provider supports it. On a provider that
     * does not, the caller supplies the top-level document's URL as a weaker stand-in and marks
     * the frame unknown - see [GlomoPayBridgeInstaller].
     */
    fun handle(
        rawMessage: String,
        webViewType: String = "main",
        sender: BridgeMessageSender = BridgeMessageSender(origin = null, isMainFrame = true),
    ) {
        if (stopped.get()) return
        try {
            val envelope = JSONObject(rawMessage).toMap()
            val type = envelope["type"]?.toString()
            if (type in PRIVILEGED_TYPES && !isTrustedSender(sender)) {
                reportUntrustedMessage(type, webViewType, sender)
                return
            }
            handleEnvelope(envelope, webViewType)
        } catch (error: Exception) {
            errorReporter.capture(
                operation = "bridge_message_parse",
                error = error,
                context = mapOf("webview_type" to webViewType),
            )
            // Never `error.message`. `JSONTokener.syntaxError` composes it as
            // "<problem> at character N of <the whole input>", so the exception describing the
            // failure is also carrying the message that failed - a bridge payload the host has no
            // business logging.
            listener?.onSdkError(listOf(SdkError(SdkErrorType.UNKNOWN, "Unable to parse WebView event")))
        }
    }

    /**
     * Dispatches an already-decoded envelope.
     *
     * Deliberately ungated: [handle] is the bridge boundary and the only thing a WebView can
     * reach, so the origin check belongs there and this stays the SDK's own dispatcher. Anything
     * that starts feeding this from a WebView has to bring the check with it.
     */
    fun handleEnvelope(envelope: Map<String, Any?>, webViewType: String = "main") {
        if (stopped.get()) return
        try {
            when (envelope["type"]?.toString()) {
                "bridge.ready" -> if (webViewType == "main") onBridgeReady()
                "console" -> handleConsole(envelope)
                "window.open" -> {
                    val url = envelope["url"] as? String ?: return
                    if (!com.glomopay.sdk.android.Validator.isValidUrl(url)) {
                        emit("flow.navigation_blocked", mapOf("reason" to "invalid_window_open_url"))
                        analytics.invalidWindowOpenUrl(webViewType)
                        return
                    }
                    analytics.bankRedirectViewed(url)
                    onWindowOpen(url)
                    emit("redirect.started", mapOf("url" to url))
                }
                "window.close" -> {
                    analytics.bankRedirectClosedByPage()
                    onWindowClose()
                    emit("redirect.completed", emptyMap())
                }
                "message" -> handlePaymentEvent(envelope["data"] as? Map<*, *>)
                "dependencies.failed_to_load" -> emitDependencyError(envelope["message"]?.toString())
                "file.input" -> emit("file.requested", envelope)
            }
        } catch (error: Exception) {
            errorReporter.capture(
                operation = "bridge_message_route",
                error = error,
                context = mapOf("webview_type" to webViewType),
            )
            // Never `error.message`. `JSONTokener.syntaxError` composes it as
            // "<problem> at character N of <the whole input>", so the exception describing the
            // failure is also carrying the message that failed - a bridge payload the host has no
            // business logging.
            listener?.onSdkError(listOf(SdkError(SdkErrorType.UNKNOWN, "Unable to parse WebView event")))
        }
    }

    /**
     * A privileged message from a document that is not ours. Reported, never raised on
     * `onSdkError`: before the page's first event that raise is the terminal error screen, so it
     * would hand any bank page a way to end a checkout it can no longer speak for.
     */
    private fun isTrustedSender(sender: BridgeMessageSender): Boolean =
        sender.isMainFrame && ConfigManager.isTrustedPageOrigin(sender.origin, trustedOrigins)

    private fun reportUntrustedMessage(type: String?, webViewType: String, sender: BridgeMessageSender) {
        analytics.bridgeMessageFromUntrustedOrigin(type, webViewType)
        errorReporter.capture(
            operation = "bridge_message_untrusted_origin",
            error = IllegalStateException("Bridge message from an untrusted frame"),
            context = mapOf(
                "webview_type" to webViewType,
                "message_type" to type,
                "is_main_frame" to sender.isMainFrame,
                // The origin, never the URL: a bank redirect carries whatever the acquirer put in
                // its query string.
                "origin" to sender.origin,
            ),
        )
    }

    private fun handleConsole(envelope: Map<String, Any?>) {
        if (!devMode) return
        val level = envelope["level"]?.toString() ?: "log"
        val message = envelope["message"]?.toString() ?: ""
        android.util.Log.println(android.util.Log.DEBUG, "GlomoPayJS/$level", message)
    }

    private fun handlePaymentEvent(rawData: Map<*, *>?) {
        if (rawData == null) return
        val data = rawData.entries.associate { it.key.toString() to it.value }
        val eventName = (data["type"] as? String)?.takeIf { it.isNotEmpty() }
            ?: data["event"]?.toString()
            ?: data["status"]?.toString()
        if (eventName != null) listener?.onEvent(eventName, data)

        val payloadData = ((data["payload"] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value })
            ?.let { data + it } ?: data

        when (eventName) {
            "payment.success", "success" -> {
                val payload = GlomoPayPayload.fromMap(payloadData)
                if (isValidPaymentPayload(payload)) completeSuccess(payload)
            }
            // A submitted bank transfer is a journey, not a payment: no paymentId and no
            // signature exist, so there is nothing a host's backend can verify. Reporting
            // it through onPaymentSuccess told merchants money had moved when it had not.
            "payment.bank_transfer_submitted" -> {
                val journey = com.glomopay.sdk.android.GlomoPayUserJourneyPayload.fromMap(
                    journeyType = com.glomopay.sdk.android.GlomoPayUserJourneyType.BANK_TRANSFER,
                    json = payloadData,
                )
                if (journey.orderId.isEmpty()) {
                    // Rejected, but never silently: a dropped journey must leave a trace.
                    errorReporter.capture(
                        operation = "thin_bank_transfer_payload",
                        error = IllegalStateException("Bank transfer payload carried no orderId"),
                        context = mapOf("keys" to payloadData.keys.sorted().joinToString(",")),
                    )
                    return
                }
                completeUserJourney(journey)
            }
            // Delivered on the event name alone. The previous rule also required a signature,
            // which a failure payload has never carried - that field exists so a host can
            // verify a success - so onPaymentFailure never fired for a confirmed decline in
            // any release build. Do not substitute another schema check here: replacing one
            // guess about the page's schema with another invites the same silent misroute the
            // next time that schema moves.
            "payment.failure", "payment.failed", "failed", "payment.error" -> {
                val payload = GlomoPayPayload.fromMap(payloadData)
                if (payload.orderId.isEmpty()) {
                    errorReporter.capture(
                        operation = "thin_payment_failure_payload",
                        error = IllegalStateException("Payment failure payload carried no orderId"),
                        context = mapOf("keys" to payloadData.keys.sorted().joinToString(",")),
                    )
                }
                // Delivered either way: the payload travels as-is in rawResponse.
                completeFailure(payload)
            }
            "payment.cancelled", "cancelled" -> completeCancelled(TerminationSource.USER_DISMISS)
            "checkout.closed" -> {
                // Null when checkout progress events are off for the merchant.
                val closedPayload = (data["payload"] as? Map<*, *>)
                    ?.entries?.associate { it.key.toString() to it.value }
                completeCancelled(TerminationSource.USER_DISMISS)
                if (isDeliverablePayload(closedPayload) && closedDelivered.compareAndSet(false, true)) {
                    listener?.onCheckoutClosed(closedFrom(closedPayload!!))
                }
            }
            "checkout.stage_changed" -> {
                val stagePayload = (data["payload"] as? Map<*, *>)
                    ?.entries?.associate { it.key.toString() to it.value }
                if (!isDeliverablePayload(stagePayload)) return
                val event = stageChangedFrom(stagePayload!!)
                if (event.isRecognised()) lastRecognisedStage = event
                if (event.stage.isNotEmpty()) lastPosition = CheckoutPosition(event.stage, event.step)
                listener?.onCheckoutStageChanged(event)
            }
            "lrs.has_education_steps" -> {
                if (EducationCarouselContract.isShowSignal(payloadData)) analytics.educationCarouselViewed()
            }
            "lrs.education_steps_failed", "lrs.education_steps_failed_to_show" ->
                analytics.educationCarouselFailed(payloadData["reason"]?.toString() ?: "render_failed")
            "dependencies.failed_to_load" -> emitDependencyError(data["message"]?.toString(), "postMessage")
        }
    }

    private fun completeSuccess(payload: GlomoPayPayload) {
        if (!terminalDelivered.compareAndSet(false, true)) return
        analytics.checkoutClosed(CloseTrigger.SDK, PaymentEvent.PAYMENT_SUCCESS, listener != null)
        listener?.onPaymentSuccess(payload)
        writeClose(GlomoCheckoutCloseReasons.COMPLETED)
        onComplete(GlomoPayResult.Success(payload.toMap()))
    }

    /**
     * Terminal like the payment callbacks - the journey is over and checkout closes -
     * but delivered through onUserJourneyCompleted, never onPaymentSuccess.
     */
    private fun completeUserJourney(payload: com.glomopay.sdk.android.GlomoPayUserJourneyPayload) {
        if (!terminalDelivered.compareAndSet(false, true)) return
        analytics.checkoutClosed(CloseTrigger.SDK, PaymentEvent.BANK_TRANSFER_SUBMITTED, listener != null)
        listener?.onUserJourneyCompleted(payload)
        // Submitted, not settled - but the customer finished what the checkout asked of them, and
        // the contract has no separate reason for it.
        writeClose(GlomoCheckoutCloseReasons.COMPLETED)
        onComplete(GlomoPayResult.JourneyCompleted(payload.toMap()))
    }

    private fun completeFailure(payload: GlomoPayPayload) {
        if (!terminalDelivered.compareAndSet(false, true)) return
        analytics.checkoutClosed(CloseTrigger.SDK, PaymentEvent.PAYMENT_FAILURE, listener != null)
        listener?.onPaymentFailure(payload)
        writeClose(GlomoCheckoutCloseReasons.ERROR)
        onComplete(GlomoPayResult.Failure("Payment failed"))
    }

    /**
     * Reports a termination the SDK itself decided on - a dismissal, a back press, a host close.
     *
     * Shares [terminalDelivered] with the page's own endings, so one checkout reports one
     * termination: a `checkout.closed` already in flight when the customer dismisses finds the
     * latch spent and delivers nothing. The Activity used to call the listener directly and leant
     * on [stop] closing the router a few lines later, which holds only while both run in the same
     * main-thread pass.
     */
    internal fun deliverTerminate(source: TerminationSource) {
        if (!terminalDelivered.compareAndSet(false, true)) return
        listener?.onPaymentTerminate(source)
    }

    /**
     * Writes the close the page never sent. Silent without a recognised stage (a null `lastStage`
     * claims "closed before opening") and where the contract has no reason for the termination.
     *
     * No outcome to weigh: a delivered result finishes the Activity, and every path here is
     * guarded on that, so a result's close is written at the result.
     */
    internal fun deliverNativeClose(source: TerminationSource) {
        val last = lastRecognisedStage ?: return
        val position = lastPosition ?: CheckoutPosition(last.stage, last.step)
        writeClose(closeReasonFor(source, position.stage) ?: return)
    }

    private fun writeClose(reason: String) {
        val last = lastRecognisedStage ?: return
        if (!closedDelivered.compareAndSet(false, true)) return
        val position = lastPosition ?: CheckoutPosition(last.stage, last.step)
        listener?.onCheckoutClosed(last.synthesisedClose(reason, nowIso8601(), position))
    }

    /** Hand-rolled rather than `java.time`: minSdk is 24 and core library desugaring is off. */
    private fun nowIso8601(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())

    private fun completeCancelled(source: TerminationSource) {
        if (!terminalDelivered.compareAndSet(false, true)) return
        analytics.checkoutClosed(CloseTrigger.USER_DISMISS)
        listener?.onPaymentTerminate(source)
        onComplete(GlomoPayResult.Cancelled)
    }

    private fun emit(name: String, data: Map<String, Any?>) {
        listener?.onEvent("glomo_android_sdk.$name", data)
    }

    private fun emitDependencyError(message: String?, source: String = "bridge") {
        onDependenciesFailed()
        analytics.checkoutFailed(CheckoutFailure.DEPENDENCIES_FAILED_TO_LOAD)
        errorReporter.capture(
            operation = "checkout_dependencies",
            error = IllegalStateException("Checkout dependencies failed"),
            context = mapOf("source" to source),
        )
        emit("checkout.dependencies_failed", mapOf(
            "message" to (message ?: "Checkout dependencies failed to load"),
            "source" to source,
        ))
    }

    private fun isValidPaymentPayload(payload: GlomoPayPayload): Boolean =
        com.glomopay.sdk.android.Validator.isValidPaymentPayload(payload)

    private companion object {
        /**
         * The types a bank or 3-D Secure page must not be able to send.
         *
         * `message` carries every payment and lifecycle event, including `payment.success`.
         * `dependencies.failed_to_load` is the checkout page reporting its own failure, and from
         * anyone else it is a way to put a checkout on the error screen.
         *
         * `window.open`, `window.close`, `console` and `file.input` are absent on purpose.
         * `GlomoPayInjectionScripts.flow` replaces `window.open`/`window.close`/`location` on the
         * bank's own document, so those arrive from bank origins by design - a bank calling
         * `window.close()` is how the overlay dismisses after a challenge. They are also
         * unprivileged: `window.open` is URL validated and only navigates the overlay the user is
         * already in.
         */
        val PRIVILEGED_TYPES = setOf("message", "dependencies.failed_to_load")
    }

    private fun JSONObject.toMap(): Map<String, Any?> = keys().asSequence().associateWith { key ->
        when (val value = get(key)) {
            JSONObject.NULL -> null
            is JSONObject -> value.toMap()
            is JSONArray -> value.toList()
            else -> value
        }
    }

    private fun JSONArray.toList(): List<Any?> = (0 until length()).map { index ->
        when (val value = get(index)) {
            JSONObject.NULL -> null
            is JSONObject -> value.toMap()
            is JSONArray -> value.toList()
            else -> value
        }
    }
}
