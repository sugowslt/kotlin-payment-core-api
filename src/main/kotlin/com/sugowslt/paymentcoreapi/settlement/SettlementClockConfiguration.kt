package com.sugowslt.paymentcoreapi.settlement

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

@Configuration(proxyBeanMethods = false)
class SettlementClockConfiguration {
    @Bean
    fun settlementClock(): Clock = Clock.systemUTC()
}
