package com.bpanda.keycloak.eventlistener;

import de.mid.smartfacts.bpm.dtos.event.v1.EventMessages;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Sends events to Kafka. Holds the (shared) producer and replaces it by a new one when it looks broken,
 * see {@link #checkHealth()}.
 */
public class KafkaAdapter {
    private static final Logger log = LoggerFactory.getLogger(KafkaAdapter.class);

    /** Number of failed sends/probes since the last successful send after which the producer is recreated. */
    static final int FAILURE_THRESHOLD = 3;
    /** Minimum time between two attempts to create a new producer. */
    static final long MIN_RECREATE_INTERVAL_MS = 30_000;
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(2);

    private static final String baseKafkaTopicNameKeycloak = "de.mid.keycloak.";
    private static final String baseKafkaTopicName = "de.mid.keycloak.realm.";

    private final Supplier<KafkaProducer> producerFactory; // null: Kafka not configured
    private volatile KafkaProducer producer;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final Object recreateLock = new Object();
    private long lastRecreateAttempt = 0;

    private final String identityPort;
    private final String identityHost;
    private final String hostAndPort;
    // Events Datei wird im Verzeichnis
    // E:\bpanda-backend\modules\libs\event-protobuf\proto
    // mit dem Kommando
    // protoc --java_out=C:\Users\csbrogi\KeycloakEventListener\src\main\java  EventMessages.proto --proto_path=E:\bpanda-backend\modules\libs\wrapper-protobuf\proto;.
    // gebaut

    /**
     * @param producerFactory creates a new producer; called at start and whenever the producer has to be replaced
     */
    public KafkaAdapter(Supplier<KafkaProducer> producerFactory, String identityHost, String identityPort, String hostAndPort) {
        this.producerFactory = producerFactory;
        this.identityHost = identityHost;
        this.identityPort = identityPort;
        this.hostAndPort = hostAndPort;
        this.producer = createProducer();
    }

    /** Adapter for the case that Kafka is not configured: never sends anything. */
    public static KafkaAdapter disabled() {
        return new KafkaAdapter(null, null, null, null);
    }

    public void send(String realmName, String subTopic, EventMessages.EventTypes eventType, EventMessages.AffectedElement affectedElement) {
        if (producer != null) {
            EventMessages.AffectedElement realmData = createAffectedElement(EventMessages.ElementTypes.ELEMENT_REALM_NAME, realmName);

            EventMessages.Event.Builder builder = EventMessages.Event.newBuilder()
                    .setEventType(eventType)
                    .setTimestamp(String.valueOf(Instant.now().toEpochMilli()))
                    .addData(realmData);

            if (affectedElement != null) {
                builder = builder.addData(affectedElement);
            }

            publish(baseKafkaTopicName + realmName, subTopic, builder.build());
        }
    }

    private void publish(String topic, String key, EventMessages.Event ev) {
        KafkaProducer p = producer;
        if (p == null) {
            return;
        }
        ProducerRecord<String, byte[]> record = new ProducerRecord<>(topic, key, ev.toByteArray());
        try {
            p.send(record, (md, ex) -> {
                if (ex != null) {
                    handleException(ex, ev);
                } else {
                    if (consecutiveFailures.getAndSet(0) > 0) {
                        log.info("Kafka producer sends successfully again");
                    }
                    log.info("Sent msg to {} with offset {} at {}", md.partition(), md.offset(), md.timestamp());
                }
            });
            p.flush();
        } catch (Exception ex) {
            // e.g. no metadata within max.block.ms or producer already closed
            handleException(ex, ev);
        }
    }

    private void handleException(Exception ex, EventMessages.Event ev) {
        int failures = consecutiveFailures.incrementAndGet();
        log.error("exception occurred in producer for review :{}, exception is {} (consecutive failures: {})", ev, ex, failures);
        if ( ex instanceof org.apache.kafka.common.errors.TimeoutException) {
            log.error("TimeoutException in Kafka producer - Kafka broker on " + hostAndPort + " not reachable? Check network connectivity and broker status.");
        }
    }

    /**
     * Checks the producer and replaces it by a new one if it is missing or looks broken: at least
     * {@link #FAILURE_THRESHOLD} failed sends (or failed probes) since the last successful send.
     * Meant to be called periodically (status timer). Replacing is throttled to one attempt per
     * {@link #MIN_RECREATE_INTERVAL_MS}.
     *
     * @return true if a new producer was created, so the caller can announce this Keycloak right away
     */
    public boolean checkHealth() {
        if (producerFactory == null) {
            return false;
        }
        try {
            if (producer != null) {
                if (consecutiveFailures.get() < FAILURE_THRESHOLD) {
                    probe();
                }
                if (consecutiveFailures.get() < FAILURE_THRESHOLD) {
                    return false; // healthy, or not enough failures yet
                }
            }
            return recreateProducer();
        } catch (Exception e) {
            log.error("Kafka health check failed: {}", e.getMessage(), e);
            return false;
        }
    }

    /** Asks the broker for the metadata of the status topic. Counts a failure when that does not work. */
    private void probe() {
        KafkaProducer p = producer;
        String keycloakId = keycloakId();
        if (p == null || keycloakId == null) {
            return;
        }
        try {
            p.partitionsFor(baseKafkaTopicNameKeycloak + keycloakId);
        } catch (Exception e) {
            int failures = consecutiveFailures.incrementAndGet();
            log.warn("Kafka probe failed ({} consecutive failures): {}", failures, e.toString());
        }
    }

    private boolean recreateProducer() {
        KafkaProducer old;
        synchronized (recreateLock) {
            long now = System.currentTimeMillis();
            if (now - lastRecreateAttempt < MIN_RECREATE_INTERVAL_MS) {
                return false;
            }
            lastRecreateAttempt = now;
            KafkaProducer fresh = createProducer();
            if (fresh == null) {
                return false; // keep the old one, try again later
            }
            old = producer;
            producer = fresh;
            consecutiveFailures.set(0);
        }
        log.warn("Kafka producer replaced by a new one (Kafka {})", hostAndPort);
        if (old != null) {
            try {
                old.close(CLOSE_TIMEOUT);
            } catch (Exception e) {
                log.warn("Closing the old Kafka producer failed: {}", e.getMessage());
            }
        }
        return true;
    }

    private KafkaProducer createProducer() {
        if (producerFactory == null) {
            return null;
        }
        try {
            KafkaProducer p = producerFactory.get();
            log.info("Kafka producer created for {}", hostAndPort);
            return p;
        } catch (Exception e) {
            log.error("cannot create kafka producer {}", e.getMessage(), e);
            return null;
        }
    }

    public void close() {
        KafkaProducer p = producer;
        producer = null;
        if (p != null) {
            try {
                p.close(CLOSE_TIMEOUT);
            } catch (Exception e) {
                log.warn("Closing the Kafka producer failed: {}", e.getMessage());
            }
        }
    }

    private String keycloakId() {
        if (identityPort == null || identityHost == null) {
            return null;
        }
        return UUID.nameUUIDFromBytes((this.identityHost + this.identityPort).getBytes()).toString();
    }

    public void sendStatusUpdate(long realmCount, String allRealms) {
        if (identityPort == null || identityHost == null) {
            log.error("identityPort or identityHost not set - make sure IDENTITY_HOST and IDENTITY_PORT in Environment are set");
            return;
        }
        if (producer != null) {
            String keycloakId = keycloakId();
            EventMessages.AffectedElement realmData = createAffectedElement(EventMessages.ElementTypes.ELEMENT_KEYCLOAK_REALMS, allRealms);
            EventMessages.AffectedElement affectedElement = EventMessages.AffectedElement.newBuilder()
                    .setElementType(EventMessages.ElementTypes.ELEMENT_KEYCLOAK_REALM_COUNT)
                    .setValue(Long.toString(realmCount))
                    .build();

            EventMessages.AffectedElement hostElement = EventMessages.AffectedElement.newBuilder()
                    .setElementType(EventMessages.ElementTypes.ELEMENT_KEYCLOAK_HOST)
                    .setValue(identityHost)
                    .build();

            EventMessages.AffectedElement portElement = EventMessages.AffectedElement.newBuilder()
                    .setElementType(EventMessages.ElementTypes.ELEMENT_KEYCLOAK_PORT)
                    .setValue(identityPort)
                    .build();

            EventMessages.Event.Builder builder = EventMessages.Event.newBuilder()
                    .setEventType(EventMessages.EventTypes.EVENT_KEYCLOAK_REALMS_INFO)
                    .setTimestamp(String.valueOf(Instant.now().toEpochMilli()))
                    .addData(realmData)
                    .addData(hostElement)
                    .addData(portElement)
                    .addData(affectedElement);

            publish(baseKafkaTopicNameKeycloak + keycloakId, "realmsinfo", builder.build());
        }
    }

    public EventMessages.AffectedElement createAffectedElement(EventMessages.ElementTypes elementType, String value) {
        return EventMessages.AffectedElement.newBuilder()
                .setElementType(elementType)
                .setValue(value)
                .build();

    }

    public boolean isValid() {
        return producer != null;
    }
}
