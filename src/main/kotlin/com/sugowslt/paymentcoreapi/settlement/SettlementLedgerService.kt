package com.sugowslt.paymentcoreapi.settlement

import com.sugowslt.paymentcoreapi.entity.Payment
import com.sugowslt.paymentcoreapi.entity.PaymentSettlement
import com.sugowslt.paymentcoreapi.repository.PaymentSettlementRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.time.ZoneId

@Service
class SettlementLedgerService(
    private val paymentSettlementRepository: PaymentSettlementRepository,
    private val settlementAmountCalculator: SettlementAmountCalculator,
    private val settlementProperties: SettlementProperties,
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

        val requestedAt = LocalDateTime.now(zone)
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
}
