package com.sugowslt.paymentcoreapi.settlement

import com.sugowslt.paymentcoreapi.entity.Payment
import com.sugowslt.paymentcoreapi.entity.PaymentCancellation
import com.sugowslt.paymentcoreapi.entity.PaymentSettlement
import com.sugowslt.paymentcoreapi.repository.PaymentSettlementRepository
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

@Service
class SettlementLedgerService(
    private val paymentSettlementRepository: PaymentSettlementRepository,
    private val settlementAmountCalculator: SettlementAmountCalculator,
    private val settlementProperties: SettlementProperties,
    private val adjustments: CancellationSettlementRepository,
    @Qualifier("settlementClock") private val clock: Clock,
    @Value("\${payment.settlement.ledger-zone:}") ledgerZone: String = "",
) : SettlementLedger {

    private val zone = ledgerZone.takeIf { it.isNotBlank() }?.let(ZoneId::of) ?: ZoneId.systemDefault()

    @Transactional
    override fun createRequestedSnapshot(payment: Payment): PaymentSettlement {
        paymentSettlementRepository.findByPaymentId(payment.id)?.let { return it }

        val calculation = settlementAmountCalculator.calculate(
            amount = payment.amount,
            feeRateBps = settlementProperties.feeRateBps,
        )

        val requestedAt = LocalDateTime.ofInstant(clock.instant(), zone)
        return paymentSettlementRepository.save(
            PaymentSettlement(
                paymentId = payment.id,
                grossAmount = calculation.grossAmount,
                feeRateBps = calculation.feeRateBps,
                feeAmount = calculation.feeAmount,
                settlementAmount = calculation.settlementAmount,
                createdAt = requestedAt,
                updatedAt = requestedAt,
            ),
        )
    }

    @Transactional
    override fun createCancellationAdjustment(
        payment: Payment,
        cancellation: PaymentCancellation,
        canceledAt: Instant,
    ): CancellationSettlementAdjustment? {
        val approval = paymentSettlementRepository.findByPaymentId(payment.id) ?: return null
        val previous = payment.canceledAmount.subtract(cancellation.cancelAmount)
        val previousNet = if (previous.signum() == 0) BigDecimal.ZERO
            else settlementAmountCalculator.calculate(previous, approval.feeRateBps).settlementAmount
        val currentNet = settlementAmountCalculator.calculate(payment.canceledAmount, approval.feeRateBps).settlementAmount

        return adjustments.save(
            CancellationSettlementAdjustment(
                cancellationId = cancellation.id,
                paymentId = payment.id,
                requestedAtEpochMs = canceledAt.toEpochMilli(),
                grossAmount = cancellation.cancelAmount.negate(),
                settlementAmount = previousNet.subtract(currentNet),
            ),
        )
    }
}
