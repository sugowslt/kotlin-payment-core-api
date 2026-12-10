package com.sugowslt.paymentcoreapi

import com.fasterxml.jackson.databind.ObjectMapper
import com.sugowslt.paymentcoreapi.entity.OutboxStatus
import com.sugowslt.paymentcoreapi.repository.PaymentOutboxEventRepository
import com.sugowslt.paymentcoreapi.security.InternalOperationsAuthorizer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.mock.mockito.MockBean
import org.springframework.http.MediaType
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CompletableFuture

@SpringBootTest(
    properties = [
        "payment.outbox.worker.enabled=false",
        "payment.gateway.provider=local",
        "payment.idempotency.redis.enabled=false",
        "payment.webhook.replay-token=local-dashboard-replay-token",
        "spring.datasource.url=jdbc:h2:mem:approval_payment_test;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.flyway.locations=classpath:db/migration/h2",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("approval-settlement")
class ApprovalSettlementOperationsTest {
    @Autowired
    private lateinit var mvc: MockMvc

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var outbox: PaymentOutboxEventRepository

    @MockBean
    private lateinit var kafka: KafkaTemplate<String, String>

    @Test
    fun `approval creates an expected entry and only the requested payment is replayed`() {
        val paymentId = approve(801)
        val otherPaymentId = approve(802)
        val brokerResult = Mockito.mock(SendResult::class.java)
        Mockito.doReturn(CompletableFuture.completedFuture(brokerResult))
            .`when`(kafka).send(anyString(), anyString(), anyString())

        val date = Instant.now().atZone(ZoneId.of("Asia/Seoul")).toLocalDate()
        mvc.get("$operations?date=$date").andExpect { status { isForbidden() } }
        mvc.get("$operations?date=$date") {
            header(InternalOperationsAuthorizer.TOKEN_HEADER, token)
        }.andExpect {
            status { isOk() }
            jsonPath("$[?(@.paymentId == '$paymentId')].grossAmount") { value("100.00") }
            jsonPath("$[?(@.paymentId == '$paymentId')].settlementAmount") { value("97.00") }
        }
        mvc.get("$operations?date=${date.minusDays(1)}") {
            header(InternalOperationsAuthorizer.TOKEN_HEADER, token)
        }.andExpect {
            status { isOk() }
            jsonPath("$") { isEmpty() }
        }

        repeat(2) {
            mvc.post("$operations/$paymentId/replay") {
                header(InternalOperationsAuthorizer.TOKEN_HEADER, token)
            }.andExpect {
                status { isAccepted() }
                jsonPath("$.status") { value("PUBLISHED") }
            }
        }
        val payloads = ArgumentCaptor.forClass(String::class.java)
        Mockito.verify(kafka, Mockito.times(2))
            .send(Mockito.eq("payment-approval-settlement.v1"), Mockito.eq(paymentId), payloads.capture())
        Mockito.verify(kafka, Mockito.times(2)).send(anyString(), anyString(), anyString())
        assertThat(payloads.allValues).hasSize(2).containsOnly(payloads.allValues.first())
        val payload = mapper.readTree(payloads.allValues.first())
        assertThat(payload.path("version").asInt()).isEqualTo(1)
        assertThat(payload.path("eventType").asText()).isEqualTo("SETTLEMENT_REQUESTED")
        assertThat(payload.path("eventId").asText()).isEqualTo("payment-approval-settlement.v1:$paymentId")
        assertThat(payload.path("currency").asText()).isEqualTo("KRW")
        assertThat(payload.path("grossAmount").asText()).isEqualTo("100.00")
        assertThat(payload.path("settlementAmount").asText()).isEqualTo("97.00")
        assertThat(payload.has("userId")).isFalse()
        val otherEvent = outbox.findAll().single {
            it.aggregateId.toString() == otherPaymentId && it.eventType == "SETTLEMENT_REQUESTED"
        }
        assertThat(otherEvent.status).isEqualTo(OutboxStatus.PENDING)
    }

    @Test
    fun `a broker rejection leaves the event unpublished`() {
        val paymentId = approve(803)
        Mockito.doReturn(CompletableFuture.failedFuture<SendResult<String, String>>(IllegalStateException("broker error")))
            .`when`(kafka).send(anyString(), anyString(), anyString())

        mvc.post("$operations/$paymentId/replay") {
            header(InternalOperationsAuthorizer.TOKEN_HEADER, token)
        }.andExpect {
            status { isServiceUnavailable() }
            jsonPath("$.status") { value("PENDING") }
            jsonPath("$.retryCount") { value(1) }
        }
        val event = outbox.findAll().single {
            it.aggregateId.toString() == paymentId && it.eventType == "SETTLEMENT_REQUESTED"
        }
        assertThat(event.publishedAt).isNull()
        assertThat(event.nextAttemptAt).isNotNull()
    }

    @Test
    fun `replay returns not found for a payment without an approval event`() {
        mvc.post("$operations/9223372036854775807/replay") {
            header(InternalOperationsAuthorizer.TOKEN_HEADER, token)
        }.andExpect { status { isNotFound() } }
        Mockito.verify(kafka, Mockito.never()).send(anyString(), anyString(), anyString())
    }

    private fun approve(orderId: Int): String {
        val id = mvc.post("/api/v1/payments") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"orderId":$orderId,"idempotencyKey":"${UUID.randomUUID()}","amount":100.00,"method":"CARD"}"""
        }.andExpect { status { isCreated() } }.andReturn().response.contentAsString
            .let { mapper.readTree(it).path("id").asText() }

        mvc.post("/api/v1/payments/$id/approve") {
            header("Idempotency-Key", UUID.randomUUID().toString())
        }.andExpect { status { isOk() } }
        return id
    }

    private companion object {
        const val operations = "/api/v1/internal/approval-settlements"
        const val token = "local-dashboard-replay-token"
    }
}
