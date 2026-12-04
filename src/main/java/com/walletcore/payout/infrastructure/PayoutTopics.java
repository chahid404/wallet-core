package com.walletcore.payout.infrastructure;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

import com.walletcore.payout.domain.PayoutStatusChanged;

@Configuration(proxyBeanMethods = false)
class PayoutTopics {

    @Bean
    NewTopic payoutStatusChangedTopic() {
        return TopicBuilder.name(PayoutStatusChanged.TOPIC).partitions(3).replicas(1).build();
    }
}
