package hisaab;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.TransactionException;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

/** Reads payments from Kafka. Kafka may deliver one more than once; the ledger counts it once. */
@Configuration
@Profile("!demo")
class KafkaIntake {
    private static final Logger log = LoggerFactory.getLogger(KafkaIntake.class);

    private final Ledger ledger;

    KafkaIntake(Ledger ledger) {
        this.ledger = ledger;
        ledger.openBank(Ledger.BANK);
    }

    @KafkaListener(topics = "${hisaab.topic}")
    void read(ConsumerRecord<String, String> message) {
        var result = ledger.settle(Payment.read(message.value()));
        log.info("Payment {}: {}{}", result.payment().id(), result.refused() == null ? "done" : result.refused(),
                result.repeated() ? " (arrived again)" : "");
    }

    /**
     * A message that can never work is set aside at once. While the database is away, payments wait, however long it
     * takes: setting them aside would lose good payments. Anything unexpected gets three more tries.
     */
    @Bean
    DefaultErrorHandler errorHandler(KafkaTemplate<String, String> kafka, @Value("${hisaab.set-aside-topic}") String setAside) {
        var recoverer = new DeadLetterPublishingRecoverer(kafka, (message, e) -> new TopicPartition(setAside, -1));
        var handler = new DefaultErrorHandler(recoverer, new FixedBackOff(1000, 3));
        handler.addNotRetryableExceptions(Invalid.class, Conflict.class);
        var patient = new ExponentialBackOff(1000, 2);
        patient.setMaxInterval(30_000);
        handler.setBackOffFunction((message, e) -> databaseAway(e) ? patient : null);
        return handler;
    }

    static boolean databaseAway(Throwable e) {
        for (; e != null; e = e.getCause()) {
            if (e instanceof DataIntegrityViolationException) {
                return false;
            }
            if (e instanceof DataAccessException || e instanceof TransactionException) {
                return true;
            }
        }
        return false;
    }

    @Bean
    NewTopic payments(@Value("${hisaab.topic}") String name) {
        return TopicBuilder.name(name).partitions(3).build();
    }

    @Bean
    NewTopic setAside(@Value("${hisaab.set-aside-topic}") String name) {
        return TopicBuilder.name(name).partitions(1).build();
    }
}
