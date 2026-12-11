package com.sugowslt.paymentcoreapi.settlement

import com.fasterxml.jackson.databind.ObjectMapper
import com.sugowslt.paymentcoreapi.entity.PaymentOutboxEvent
import com.sugowslt.paymentcoreapi.repository.PaymentSettlementRepository
import com.sugowslt.paymentcoreapi.service.PaymentOutboxPublisher
import com.sugowslt.paymentcoreapi.service.PaymentOutboxService
import org.springframework.context.annotation.Profile
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

@Component
@Profile("approval-settlement")
class KafkaApprovalSettlementPublisher(
    private val kafka: KafkaTemplate<String, String>,
    private val settlements: PaymentSettlementRepository,
    private val mapper: ObjectMapper,
) : PaymentOutboxPublisher {
    override fun publish(event: PaymentOutboxEvent) {
        if (event.eventType == CANCELLATION_SETTLEMENT_REQUESTED) {
            val paymentId = mapper.readTree(event.payload).path("paymentId").textValue()
            send(CANCELLATION_SETTLEMENT_TOPIC, checkNotNull(paymentId), event.payload)
            return
        }
        if (event.eventType != PaymentOutboxService.SETTLEMENT_REQUESTED) return

        val snapshot = checkNotNull(settlements.findByPaymentId(event.aggregateId)) {
            "Approval settlement snapshot missing for payment ${event.aggregateId}"
        }
        val entry = ApprovalSettlementEntry.from(snapshot)
        val payload = mapOf(
            "version" to 1,
            "eventType" to event.eventType,
            "eventId" to "$APPROVAL_SETTLEMENT_TOPIC:${entry.paymentId}",
            "paymentId" to entry.paymentId,
            "requestedAtEpochMs" to entry.requestedAtEpochMs,
            "currency" to entry.currency,
            "grossAmount" to entry.grossAmount,
            "settlementAmount" to entry.settlementAmount,
        )
        send(APPROVAL_SETTLEMENT_TOPIC, entry.paymentId, mapper.writeValueAsString(payload))
    }

    private fun send(topic: String, paymentId: String, payload: String) {
        kafka.send(topic, paymentId, payload).get(6, TimeUnit.SECONDS)
    }
}
