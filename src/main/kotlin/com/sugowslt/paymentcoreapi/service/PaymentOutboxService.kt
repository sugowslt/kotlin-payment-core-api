package com.sugowslt.paymentcoreapi.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.sugowslt.paymentcoreapi.controller.dto.PaymentOutboxMetricsResponse
import com.sugowslt.paymentcoreapi.controller.dto.PaymentOutboxRetryResponse
import com.sugowslt.paymentcoreapi.entity.OutboxStatus
import com.sugowslt.paymentcoreapi.entity.Payment
import com.sugowslt.paymentcoreapi.entity.PaymentCancellation
import com.sugowslt.paymentcoreapi.entity.PaymentOutboxEvent
import com.sugowslt.paymentcoreapi.entity.PaymentSettlement
import com.sugowslt.paymentcoreapi.exception.InvalidOutboxStatusException
import com.sugowslt.paymentcoreapi.exception.OutboxEventNotFoundException
import com.sugowslt.paymentcoreapi.repository.PaymentOutboxEventRepository
import com.sugowslt.paymentcoreapi.settlement.SettlementLedger
import com.sugowslt.paymentcoreapi.settlement.CANCELLATION_SETTLEMENT_REQUESTED
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.time.Instant

@Service
class PaymentOutboxService @Autowired constructor(
    private val paymentOutboxEventRepository: PaymentOutboxEventRepository,
    private val objectMapper: ObjectMapper,
    private val paymentOutboxPublisher: PaymentOutboxPublisher,
    private val outboxOperationsProperties: OutboxOperationsProperties,
    private val settlementLedgerService: SettlementLedger,
) {

    constructor(
        paymentOutboxEventRepository: PaymentOutboxEventRepository,
        objectMapper: ObjectMapper,
        paymentOutboxPublisher: PaymentOutboxPublisher,
        outboxOperationsProperties: OutboxOperationsProperties,
    ) : this(
        paymentOutboxEventRepository,
        objectMapper,
        paymentOutboxPublisher,
        outboxOperationsProperties,
        NoopSettlementLedgerService(),
    )

    @Transactional
    fun enqueuePaymentEvent(payment: Payment, eventType: String) {
        val settlement = if (eventType in APPROVAL_EVENT_TYPES) {
            settlementLedgerService.createRequestedSnapshot(payment)
        } else {
            null
        }

        paymentOutboxEventRepository.save(createEvent(payment, eventType, settlement))

        if (settlement != null) {
            paymentOutboxEventRepository.save(
                createEvent(payment, SETTLEMENT_REQUESTED, settlement),
            )
        }
    }

    @Transactional
    fun enqueueCancellation(payment: Payment, cancellation: PaymentCancellation, canceledAt: Instant) {
        paymentOutboxEventRepository.save(createEvent(payment, "PAYMENT_CANCELED"))
        val adjustment = settlementLedgerService.createCancellationAdjustment(payment, cancellation, canceledAt)
            ?: return
        paymentOutboxEventRepository.save(
            PaymentOutboxEvent(
                aggregateType = "PAYMENT_CANCELLATION",
                aggregateId = adjustment.cancellationId,
                eventType = CANCELLATION_SETTLEMENT_REQUESTED,
                payload = objectMapper.writeValueAsString(adjustment.entry()),
            ),
        )
    }

    @Transactional(readOnly = true)
    fun metrics(): PaymentOutboxMetricsResponse {
        return PaymentOutboxMetricsResponse(
            pendingEvents = paymentOutboxEventRepository.countByStatus(OutboxStatus.PENDING),
            retryingEvents = paymentOutboxEventRepository
                .countByStatusAndRetryCountGreaterThan(OutboxStatus.PENDING, 0),
            publishedEvents = paymentOutboxEventRepository.countByStatus(OutboxStatus.PUBLISHED),
            failedEvents = paymentOutboxEventRepository.countByStatus(OutboxStatus.FAILED),
        )
    }

    @Transactional
    fun publishPending(): PaymentOutboxMetricsResponse {
        val now = LocalDateTime.now()
        paymentOutboxEventRepository
            .findTop50ByStatusAndNextAttemptAtLessThanEqualOrderByCreatedAtAsc(OutboxStatus.PENDING, now)
            .forEach(::attemptPublish)

        return metrics()
    }

    @Transactional
    fun replaySettlement(paymentId: Long): PaymentOutboxRetryResponse? = replay(paymentId, SETTLEMENT_REQUESTED)

    @Transactional
    fun replayCancellationSettlement(cancellationId: Long): PaymentOutboxRetryResponse? =
        replay(cancellationId, CANCELLATION_SETTLEMENT_REQUESTED)

    private fun replay(aggregateId: Long, eventType: String): PaymentOutboxRetryResponse? {
        val event = paymentOutboxEventRepository
            .findFirstByAggregateIdAndEventTypeOrderByIdAsc(aggregateId, eventType)
            ?: return null

        event.status = OutboxStatus.PENDING
        event.publishedAt = null
        event.retryCount = 0
        attemptPublish(event)
        return event.toRetryResponse()
    }

    private fun attemptPublish(event: PaymentOutboxEvent) {
        try {
            paymentOutboxPublisher.publish(event)
            event.status = OutboxStatus.PUBLISHED
            event.publishedAt = LocalDateTime.now()
            event.lastError = null
            event.nextAttemptAt = null
        } catch (ex: Exception) {
            if (ex is InterruptedException) Thread.currentThread().interrupt()
            event.retryCount += 1
            event.lastError = (ex.message ?: ex.javaClass.simpleName).take(500)

            if (event.retryCount >= outboxOperationsProperties.maxRetries.coerceAtLeast(1)) {
                event.status = OutboxStatus.FAILED
                event.nextAttemptAt = null
            } else {
                val delay = outboxOperationsProperties.retryDelaySeconds.coerceAtLeast(0)
                event.nextAttemptAt = LocalDateTime.now().plusSeconds(delay)
            }
        }
    }

    @Transactional
    fun retryFailed(eventId: Long): PaymentOutboxRetryResponse {
        val event = paymentOutboxEventRepository.findById(eventId).orElseThrow {
            OutboxEventNotFoundException(eventId)
        }

        if (event.status != OutboxStatus.FAILED) {
            throw InvalidOutboxStatusException(eventId, event.status)
        }

        event.status = OutboxStatus.PENDING
        event.retryCount = 0
        event.lastError = null
        event.nextAttemptAt = LocalDateTime.now()

        return event.toRetryResponse()
    }

    private fun PaymentOutboxEvent.toRetryResponse() = PaymentOutboxRetryResponse(
        eventId = id,
        status = status,
        retryCount = retryCount,
        nextAttemptAt = nextAttemptAt,
    )

    private fun createEvent(
        payment: Payment,
        eventType: String,
        settlement: PaymentSettlement? = null,
    ) = PaymentOutboxEvent(
        aggregateId = payment.id,
        eventType = eventType,
        payload = objectMapper.writeValueAsString(
            mapOf(
                "paymentId" to payment.id,
                "orderId" to payment.orderId,
                "status" to payment.status.name,
                "canceledAmount" to payment.canceledAmount,
                "providerTransactionId" to payment.providerTransactionId,
                "settlement" to settlement?.let {
                    mapOf(
                        "settlementId" to it.id,
                        "grossAmount" to it.grossAmount,
                        "feeRateBps" to it.feeRateBps,
                        "feeAmount" to it.feeAmount,
                        "settlementAmount" to it.settlementAmount,
                        "status" to it.status.name,
                    )
                },
            ),
        ),
    )

    companion object {
        const val SETTLEMENT_REQUESTED = "SETTLEMENT_REQUESTED"
        private val APPROVAL_EVENT_TYPES = setOf("PAYMENT_APPROVED", "PAYMENT_APPROVED_BY_WEBHOOK")
    }
}

private class NoopSettlementLedgerService : SettlementLedger {
    override fun createRequestedSnapshot(payment: Payment): PaymentSettlement? = null

    override fun createCancellationAdjustment(payment: Payment, cancellation: PaymentCancellation, canceledAt: Instant) = null
}
