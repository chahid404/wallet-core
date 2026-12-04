package com.walletcore.ledger.infrastructure;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

import com.walletcore.ledger.domain.LedgerTransactionPosted;

@Configuration(proxyBeanMethods = false)
class LedgerTopics {

    @Bean
    NewTopic ledgerTransactionPostedTopic() {
        return TopicBuilder.name(LedgerTransactionPosted.TOPIC).partitions(3).replicas(1).build();
    }
}
