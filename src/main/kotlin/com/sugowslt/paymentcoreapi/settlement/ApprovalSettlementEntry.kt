package com.sugowslt.paymentcoreapi.settlement

import com.sugowslt.paymentcoreapi.entity.PaymentSettlement
import java.time.ZoneId

internal val APPROVAL_SETTLEMENT_ZONE: ZoneId = ZoneId.of("Asia/Seoul")
internal const val APPROVAL_SETTLEMENT_TOPIC = "payment-approval-settlement.v1"

data class ApprovalSettlementEntry(
    val paymentId: String,
    val requestedAtEpochMs: Long,
    val currency: String,
    val grossAmount: String,
    val settlementAmount: String,
) {
    companion object {
        fun from(snapshot: PaymentSettlement) = ApprovalSettlementEntry(
            paymentId = snapshot.paymentId.toString(),
            requestedAtEpochMs = snapshot.createdAt.atZone(APPROVAL_SETTLEMENT_ZONE).toInstant().toEpochMilli(),
            currency = "KRW",
            grossAmount = snapshot.grossAmount.toPlainString(),
            settlementAmount = snapshot.settlementAmount.toPlainString(),
        )
    }
}
