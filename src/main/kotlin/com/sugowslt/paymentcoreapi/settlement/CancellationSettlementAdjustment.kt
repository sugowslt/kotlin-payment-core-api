package com.sugowslt.paymentcoreapi.settlement

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import java.math.BigDecimal

internal const val CANCELLATION_SETTLEMENT_TOPIC = "payment-cancellation-settlement.v1"
internal const val CANCELLATION_SETTLEMENT_REQUESTED = "CANCELLATION_SETTLEMENT_REQUESTED"

@Entity
@Table(name = "payment_cancellation_settlements")
class CancellationSettlementAdjustment(
    @Id
    @Column(name = "cancellation_id")
    val cancellationId: Long,
    @Column(name = "payment_id", nullable = false, updatable = false)
    val paymentId: Long,
    @Column(name = "requested_at_epoch_ms", nullable = false, updatable = false)
    val requestedAtEpochMs: Long,
    @Column(name = "gross_amount", nullable = false, precision = 18, scale = 2, updatable = false)
    val grossAmount: BigDecimal,
    @Column(name = "settlement_amount", nullable = false, precision = 18, scale = 2, updatable = false)
    val settlementAmount: BigDecimal,
) {
    fun entry() = CancellationSettlementEntry(
        cancellationId = cancellationId.toString(),
        paymentId = paymentId.toString(),
        requestedAtEpochMs = requestedAtEpochMs,
        grossAmount = grossAmount.setScale(2).toPlainString(),
        settlementAmount = settlementAmount.setScale(2).toPlainString(),
    )
}

interface CancellationSettlementRepository : JpaRepository<CancellationSettlementAdjustment, Long> {
    fun findByRequestedAtEpochMsGreaterThanEqualAndRequestedAtEpochMsLessThanOrderByCancellationId(
        start: Long,
        end: Long,
    ): List<CancellationSettlementAdjustment>

}

data class CancellationSettlementEntry(
    val cancellationId: String,
    val paymentId: String,
    val requestedAtEpochMs: Long,
    val grossAmount: String,
    val settlementAmount: String,
) {
    val version: Int get() = 1
    val eventType: String get() = CANCELLATION_SETTLEMENT_REQUESTED
    val eventId: String get() = "$CANCELLATION_SETTLEMENT_TOPIC:$cancellationId"
    val currency: String get() = "KRW"
}
