package com.sugowslt.paymentcoreapi.controller

import com.sugowslt.paymentcoreapi.controller.dto.PaymentOutboxRetryResponse
import com.sugowslt.paymentcoreapi.entity.InternalOperationAuditOutcome
import com.sugowslt.paymentcoreapi.entity.OutboxStatus
import com.sugowslt.paymentcoreapi.filter.TraceIdFilter
import com.sugowslt.paymentcoreapi.repository.PaymentSettlementRepository
import com.sugowslt.paymentcoreapi.security.InternalOperationsAuthorizer
import com.sugowslt.paymentcoreapi.service.InternalOperationAuditService
import com.sugowslt.paymentcoreapi.service.PaymentOutboxService
import com.sugowslt.paymentcoreapi.settlement.ApprovalSettlementEntry
import com.sugowslt.paymentcoreapi.settlement.APPROVAL_SETTLEMENT_ZONE
import com.sugowslt.paymentcoreapi.settlement.CancellationSettlementAdjustment
import com.sugowslt.paymentcoreapi.settlement.CancellationSettlementEntry
import com.sugowslt.paymentcoreapi.settlement.CancellationSettlementRepository
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate

@RestController
@Profile("approval-settlement")
@RequestMapping("/api/v1/internal/approval-settlements")
class ApprovalSettlementOperationsController(
    private val settlements: PaymentSettlementRepository,
    private val adjustments: CancellationSettlementRepository,
    private val outbox: PaymentOutboxService,
    private val authorizer: InternalOperationsAuthorizer,
    private val audit: InternalOperationAuditService,
) {
    @GetMapping
    fun expected(
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) date: LocalDate,
        @RequestHeader(name = InternalOperationsAuthorizer.TOKEN_HEADER, required = false) token: String?,
    ): List<ApprovalSettlementEntry> {
        authorizer.authorize(token)
        return settlements.findByCreatedAtGreaterThanEqualAndCreatedAtLessThanOrderByPaymentId(
            date.atStartOfDay(),
            date.plusDays(1).atStartOfDay(),
        ).map(ApprovalSettlementEntry::from)
    }

    @GetMapping("/adjustments")
    fun expectedAdjustments(
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) date: LocalDate,
        @RequestHeader(name = InternalOperationsAuthorizer.TOKEN_HEADER, required = false) token: String?,
    ): List<CancellationSettlementEntry> {
        authorizer.authorize(token)
        return adjustments.findByRequestedAtEpochMsGreaterThanEqualAndRequestedAtEpochMsLessThanOrderByCancellationId(
            date.atStartOfDay(APPROVAL_SETTLEMENT_ZONE).toInstant().toEpochMilli(),
            date.plusDays(1).atStartOfDay(APPROVAL_SETTLEMENT_ZONE).toInstant().toEpochMilli(),
        ).map(CancellationSettlementAdjustment::entry)
    }

    @PostMapping("/{paymentId}/replay")
    fun replay(
        @PathVariable paymentId: Long,
        @RequestHeader(name = InternalOperationsAuthorizer.TOKEN_HEADER, required = false) token: String?,
        request: HttpServletRequest,
    ): ResponseEntity<PaymentOutboxRetryResponse> {
        authorizer.authorize(token)
        return replayResponse("APPROVAL_SETTLEMENT_REPLAY", paymentId, outbox.replaySettlement(paymentId), request)
    }

    @PostMapping("/adjustments/{cancellationId}/replay")
    fun replayAdjustment(
        @PathVariable cancellationId: Long,
        @RequestHeader(name = InternalOperationsAuthorizer.TOKEN_HEADER, required = false) token: String?,
        request: HttpServletRequest,
    ): ResponseEntity<PaymentOutboxRetryResponse> {
        authorizer.authorize(token)
        val result = outbox.replayCancellationSettlement(cancellationId)
        return replayResponse("CANCELLATION_SETTLEMENT_REPLAY", cancellationId, result, request)
    }

    private fun replayResponse(
        operation: String,
        id: Long,
        result: PaymentOutboxRetryResponse?,
        request: HttpServletRequest,
    ): ResponseEntity<PaymentOutboxRetryResponse> {
        val status = when (result?.status) {
            null -> HttpStatus.NOT_FOUND
            OutboxStatus.PUBLISHED -> HttpStatus.ACCEPTED
            else -> HttpStatus.SERVICE_UNAVAILABLE
        }
        audit.record(
            operation,
            id.toString(),
            if (status == HttpStatus.ACCEPTED) InternalOperationAuditOutcome.SUCCESS else InternalOperationAuditOutcome.FAILED,
            request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE)?.toString(),
            status.name,
        )
        return ResponseEntity.status(status).body(result)
    }
}
