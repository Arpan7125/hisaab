package hisaab;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.TransactionException;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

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
        var handler = new DefaultErrorHandler((message, e) -> setAside(kafka, setAside, message, e), new FixedBackOff(1000, 3));
        handler.addNotRetryableExceptions(Invalid.class, Conflict.class);
        var patient = new ExponentialBackOff(1000, 2);
        patient.setMaxInterval(30_000);
        handler.setBackOffFunction((message, e) -> databaseAway(e) ? patient : null);
        return handler;
    }

    /**
     * Notes where the message was and why it failed, with the beginning of its text. A whole copy could be larger than
     * Kafka allows, and then one broken message would hold up everything behind it.
     */
    private static void setAside(KafkaTemplate<String, String> kafka, String topic, ConsumerRecord<?, ?> message, Exception e) {
        var root = NestedExceptionUtils.getMostSpecificCause(e);
        String from = message.topic() + "/" + message.partition() + "/" + message.offset();
        var copy = new ProducerRecord<>(topic, start(message.key(), 200), start(message.value(), 10_000));
        copy.headers().add("from", from.getBytes(StandardCharsets.UTF_8));
        copy.headers().add("why", start(root.toString(), 500).getBytes(StandardCharsets.UTF_8));
        log.warn("Message {} is set aside: {}", from, start(root.getMessage(), 500));
        try {
            kafka.send(copy).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Stopped while setting a message aside", interrupted);
        } catch (Exception failed) {
            throw new IllegalStateException("Could not set a message aside", failed); // It is read again.
        }
    }

    private static String start(Object text, int most) {
        String all = text == null ? null : text.toString();
        return all == null || all.length() <= most ? all : all.substring(0, most) + "…";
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

    /** Kafka normally throws messages away after a week. These stay, so that a long outage loses nothing. */
    @Bean
    NewTopic payments(@Value("${hisaab.topic}") String name) {
        return TopicBuilder.name(name).partitions(3).config("retention.ms", "-1").build();
    }

    @Bean
    NewTopic setAside(@Value("${hisaab.set-aside-topic}") String name) {
        return TopicBuilder.name(name).partitions(1).config("retention.ms", "-1").build();
    }
}
