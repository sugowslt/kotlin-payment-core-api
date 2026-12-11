package com.sugowslt.paymentcoreapi.settlement

import com.sugowslt.paymentcoreapi.entity.Payment
import com.sugowslt.paymentcoreapi.entity.PaymentCancellation
import com.sugowslt.paymentcoreapi.entity.PaymentSettlement
import java.time.Instant

interface SettlementLedger {
    fun createRequestedSnapshot(payment: Payment): PaymentSettlement?

    fun createCancellationAdjustment(
        payment: Payment,
        cancellation: PaymentCancellation,
        canceledAt: Instant,
    ): CancellationSettlementAdjustment?
}
