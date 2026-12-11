package com.sugowslt.paymentcoreapi

import com.fasterxml.jackson.databind.ObjectMapper
import com.sugowslt.paymentcoreapi.entity.OutboxStatus
import com.sugowslt.paymentcoreapi.repository.PaymentOutboxEventRepository
import com.sugowslt.paymentcoreapi.security.InternalOperationsAuthorizer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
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
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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

    @MockBean(name = "settlementClock")
    private lateinit var clock: Clock

    @BeforeEach
    fun setSettlementTime() {
        Mockito.`when`(clock.instant()).thenReturn(Instant.parse("2026-10-01T03:00:00Z"))
    }

    @Test
    fun `approval creates an expected entry and only the requested payment is replayed`() {
        val paymentId = approve(801)
        val otherPaymentId = approve(802)
        val brokerResult = Mockito.mock(SendResult::class.java)
        Mockito.doReturn(CompletableFuture.completedFuture(brokerResult))
            .`when`(kafka).send(anyString(), anyString(), anyString())

        val date = clock.instant().atZone(ZoneId.of("Asia/Seoul")).toLocalDate()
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

    @Test
    fun `next day cancellation and a second cancellation create separate adjustments and replay keeps the same event`() {
        val beforeMidnight = Instant.parse("2026-12-10T14:59:59.999Z")
        val atMidnight = beforeMidnight.plusMillis(1)
        Mockito.`when`(clock.instant()).thenReturn(beforeMidnight)
        val paymentId = approve(804, "10000.00")

        Mockito.`when`(clock.instant()).thenReturn(atMidnight)
        val firstKey = UUID.randomUUID().toString()
        cancel(paymentId, firstKey, "3000.00")
        cancel(paymentId, firstKey, "3000.00")

        val approvalDate = "2026-12-10"
        val cancelDate = "2026-12-11"
        val adjustmentPath = "$operations/adjustments"
        mvc.get("$adjustmentPath?date=$approvalDate") { header(InternalOperationsAuthorizer.TOKEN_HEADER, token) }
            .andExpect {
                status { isOk() }
                jsonPath("$") { isEmpty() }
            }
        mvc.get("$adjustmentPath?date=$cancelDate").andExpect { status { isForbidden() } }
        val first = mvc.get("$adjustmentPath?date=$cancelDate") {
            header(InternalOperationsAuthorizer.TOKEN_HEADER, token)
        }.andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(1) }
            jsonPath("$[0].paymentId") { value(paymentId) }
            jsonPath("$[0].requestedAtEpochMs") { value(atMidnight.toEpochMilli()) }
            jsonPath("$[0].grossAmount") { value("-3000.00") }
            jsonPath("$[0].settlementAmount") { value("-2910.00") }
        }.andReturn().response.contentAsString.let { mapper.readTree(it)[0] }

        cancel(paymentId, UUID.randomUUID().toString(), "2000.00")
        mvc.get("$adjustmentPath?date=$cancelDate") { header(InternalOperationsAuthorizer.TOKEN_HEADER, token) }
            .andExpect {
                status { isOk() }
                jsonPath("$.length()") { value(2) }
                jsonPath("$[1].paymentId") { value(paymentId) }
                jsonPath("$[1].grossAmount") { value("-2000.00") }
                jsonPath("$[1].settlementAmount") { value("-1940.00") }
            }
        mvc.get("$operations?date=$approvalDate") { header(InternalOperationsAuthorizer.TOKEN_HEADER, token) }
            .andExpect {
                status { isOk() }
                jsonPath("$[?(@.paymentId == '$paymentId')].grossAmount") { value("10000.00") }
                jsonPath("$[?(@.paymentId == '$paymentId')].settlementAmount") { value("9700.00") }
            }

        Mockito.doReturn(CompletableFuture.completedFuture(Mockito.mock(SendResult::class.java)))
            .`when`(kafka).send(anyString(), anyString(), anyString())
        val cancellationId = first.path("cancellationId").textValue()
        repeat(2) {
            mvc.post("$adjustmentPath/$cancellationId/replay") { header(InternalOperationsAuthorizer.TOKEN_HEADER, token) }
                .andExpect {
                    status { isAccepted() }
                    jsonPath("$.status") { value("PUBLISHED") }
                }
        }
        val payloads = ArgumentCaptor.forClass(String::class.java)
        Mockito.verify(kafka, Mockito.times(2))
            .send(Mockito.eq("payment-cancellation-settlement.v1"), Mockito.eq(paymentId), payloads.capture())
        assertThat(payloads.allValues.map { mapper.readTree(it) }).containsExactly(first, first)
        Mockito.verify(kafka, Mockito.times(2)).send(anyString(), anyString(), anyString())
        val adjustmentEvents = outbox.findAll().filter { it.eventType == "CANCELLATION_SETTLEMENT_REQUESTED" }
        val secondEvent = adjustmentEvents.single { it.aggregateId.toString() != cancellationId &&
            mapper.readTree(it.payload).path("paymentId").textValue() == paymentId }
        assertThat(secondEvent.status).isEqualTo(OutboxStatus.PENDING)
        assertThat(outbox.findAll().single { it.aggregateId.toString() == paymentId && it.eventType == "SETTLEMENT_REQUESTED" }.status)
            .isEqualTo(OutboxStatus.PENDING)
    }

    @Test
    fun `rounding once on cumulative cancellations fully reverses the original net`() {
        Mockito.`when`(clock.instant()).thenReturn(Instant.parse("2026-11-20T02:00:00Z"))
        val paymentId = approve(805, "0.32")
        cancel(paymentId, UUID.randomUUID().toString(), "0.16")
        cancel(paymentId, UUID.randomUUID().toString(), "0.16")
        mvc.get("$operations/adjustments?date=2026-11-20") { header(InternalOperationsAuthorizer.TOKEN_HEADER, token) }
            .andExpect {
                status { isOk() }
                jsonPath("$.length()") { value(2) }
                jsonPath("$[0].settlementAmount") { value("-0.16") }
                jsonPath("$[1].settlementAmount") { value("-0.15") }
            }
        mvc.get("$operations?date=2026-11-20") { header(InternalOperationsAuthorizer.TOKEN_HEADER, token) }
            .andExpect {
                status { isOk() }
                jsonPath("$[0].settlementAmount") { value("0.31") }
            }
    }

    @Test
    fun `concurrent cancellations that exceed the balance post only the accepted adjustment`() {
        Mockito.`when`(clock.instant()).thenReturn(Instant.parse("2026-11-21T02:00:00Z"))
        val paymentId = approve(806, "10000.00")
        val executor = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val statuses = try {
            val requests = listOf("6000.00", "5000.00").map { amount ->
                executor.submit<Int> {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    mvc.post("/api/v1/payments/$paymentId/cancel") {
                        header("Idempotency-Key", UUID.randomUUID().toString())
                        contentType = MediaType.APPLICATION_JSON
                        content = """{"cancelAmount":$amount}"""
                    }.andReturn().response.status
                }
            }
            check(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            requests.map { it.get(10, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
        assertThat(statuses).containsExactlyInAnyOrder(200, 400)
        val adjustment = mvc.get("$operations/adjustments?date=2026-11-21") {
            header(InternalOperationsAuthorizer.TOKEN_HEADER, token)
        }.andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(1) }
            jsonPath("$[0].paymentId") { value(paymentId) }
        }.andReturn().response.contentAsString.let { mapper.readTree(it)[0] }
        val expected = if (statuses.first() == 200) "-6000.00" to "-5820.00" else "-5000.00" to "-4850.00"
        assertThat(adjustment.path("grossAmount").textValue() to adjustment.path("settlementAmount").textValue())
            .isEqualTo(expected)
    }

    private fun cancel(paymentId: String, key: String, amount: String) {
        mvc.post("/api/v1/payments/$paymentId/cancel") {
            header("Idempotency-Key", key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"cancelAmount":$amount}"""
        }.andExpect { status { isOk() } }
    }

    private fun approve(orderId: Int, amount: String = "100.00"): String {
        val id = mvc.post("/api/v1/payments") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"orderId":$orderId,"idempotencyKey":"${UUID.randomUUID()}","amount":$amount,"method":"CARD"}"""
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
