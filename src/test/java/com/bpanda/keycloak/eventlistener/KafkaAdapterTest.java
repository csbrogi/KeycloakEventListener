package com.bpanda.keycloak.eventlistener;

import de.mid.smartfacts.bpm.dtos.event.v1.EventMessages;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SuppressWarnings({"unchecked", "rawtypes"})
class KafkaAdapterTest {

    @Test
    void isValidDependsOnProducer() {
        assertFalse(new KafkaAdapter(null, "host", "8080", "kafka:9092").isValid());
        assertTrue(new KafkaAdapter(() -> mock(KafkaProducer.class), "host", "8080", "kafka:9092").isValid());
    }

    @Test
    void createAffectedElementSetsTypeAndValue() {
        KafkaAdapter adapter = new KafkaAdapter(null, "host", "8080", "kafka:9092");

        EventMessages.AffectedElement element =
                adapter.createAffectedElement(EventMessages.ElementTypes.ELEMENT_USER_IDS, "42");

        assertEquals(EventMessages.ElementTypes.ELEMENT_USER_IDS, element.getElementType());
        assertEquals("42", element.getValue());
    }

    @Test
    void sendWithoutProducerDoesNothing() {
        KafkaAdapter adapter = new KafkaAdapter(null, "host", "8080", "kafka:9092");

        assertDoesNotThrow(() -> adapter.send("realm", "users.added",
                EventMessages.EventTypes.EVENT_KEYCLOAK_USERS_ADDED, null));
    }

    @Test
    void sendPublishesEventToRealmTopic() throws Exception {
        KafkaProducer producer = mock(KafkaProducer.class);
        KafkaAdapter adapter = new KafkaAdapter(() -> producer, "host", "8080", "kafka:9092");
        EventMessages.AffectedElement user =
                adapter.createAffectedElement(EventMessages.ElementTypes.ELEMENT_USER_IDS, "42");

        adapter.send("myrealm", "users.added", EventMessages.EventTypes.EVENT_KEYCLOAK_USERS_ADDED, user);

        ArgumentCaptor<ProducerRecord> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(producer).send(captor.capture(), any());
        verify(producer).flush();

        ProducerRecord<String, byte[]> record = captor.getValue();
        assertEquals("de.mid.keycloak.realm.myrealm", record.topic());
        assertEquals("users.added", record.key());

        EventMessages.Event event = EventMessages.Event.parseFrom(record.value());
        assertEquals(EventMessages.EventTypes.EVENT_KEYCLOAK_USERS_ADDED, event.getEventType());
        assertEquals(2, event.getDataCount());
        assertEquals(EventMessages.ElementTypes.ELEMENT_REALM_NAME, event.getData(0).getElementType());
        assertEquals("myrealm", event.getData(0).getValue());
        assertEquals(user, event.getData(1));
    }

    @Test
    void sendWithoutAffectedElementOnlyContainsRealmName() throws Exception {
        KafkaProducer producer = mock(KafkaProducer.class);
        KafkaAdapter adapter = new KafkaAdapter(() -> producer, "host", "8080", "kafka:9092");

        adapter.send("myrealm", "realm.added", EventMessages.EventTypes.EVENT_KEYCLOAK_USERS_ADDED, null);

        ArgumentCaptor<ProducerRecord> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(producer).send(captor.capture(), any());
        EventMessages.Event event = EventMessages.Event.parseFrom((byte[]) captor.getValue().value());
        assertEquals(1, event.getDataCount());
    }

    @Test
    void statusUpdateIsSkippedWithoutIdentityHostOrPort() {
        KafkaProducer producer = mock(KafkaProducer.class);

        new KafkaAdapter(() -> producer, null, "8080", "kafka:9092").sendStatusUpdate(1, "a");
        new KafkaAdapter(() -> producer, "host", null, "kafka:9092").sendStatusUpdate(1, "a");

        verifyNoInteractions(producer);
    }

    @Test
    void statusUpdateIsPublishedToKeycloakTopic() throws Exception {
        KafkaProducer producer = mock(KafkaProducer.class);
        KafkaAdapter adapter = new KafkaAdapter(() -> producer, "host", "8080", "kafka:9092");

        adapter.sendStatusUpdate(3, "a,b,c");

        ArgumentCaptor<ProducerRecord> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(producer).send(captor.capture(), any());
        verify(producer).flush();

        String expectedId = UUID.nameUUIDFromBytes("host8080".getBytes()).toString();
        assertEquals("de.mid.keycloak." + expectedId, captor.getValue().topic());
        assertEquals("realmsinfo", captor.getValue().key());

        EventMessages.Event event = EventMessages.Event.parseFrom((byte[]) captor.getValue().value());
        assertEquals(EventMessages.EventTypes.EVENT_KEYCLOAK_REALMS_INFO, event.getEventType());
        assertEquals(4, event.getDataCount());
        assertTrue(event.getDataList().stream().anyMatch(e ->
                e.getElementType() == EventMessages.ElementTypes.ELEMENT_KEYCLOAK_REALM_COUNT
                        && e.getValue().equals("3")));
    }

    // --- health check / producer replacement ---

    private static final EventMessages.EventTypes TYPE = EventMessages.EventTypes.EVENT_KEYCLOAK_USERS_ADDED;

    /** Hands out the given producers one after the other; an element of null makes the creation fail. */
    private static Supplier<KafkaProducer> producers(List<KafkaProducer> created, KafkaProducer... mocks) {
        List<KafkaProducer> queue = new ArrayList<>(java.util.Arrays.asList(mocks));
        return () -> {
            KafkaProducer next = queue.remove(0);
            if (next == null) {
                throw new IllegalStateException("cannot create producer");
            }
            created.add(next);
            return next;
        };
    }

    private static KafkaProducer failingProducer() {
        KafkaProducer producer = mock(KafkaProducer.class);
        when(producer.send(any(), any())).thenThrow(new RuntimeException("broker down"));
        return producer;
    }

    @Test
    void healthyProducerIsNotReplaced() {
        KafkaProducer producer = mock(KafkaProducer.class);
        List<KafkaProducer> created = new ArrayList<>();
        KafkaAdapter adapter = new KafkaAdapter(producers(created, producer), "host", "8080", "kafka:9092");

        assertFalse(adapter.checkHealth());
        assertFalse(adapter.checkHealth());

        assertEquals(1, created.size());
        verify(producer, never()).close(any(Duration.class));
    }

    @Test
    void producerIsReplacedAfterRepeatedSendFailures() {
        KafkaProducer broken = failingProducer();
        KafkaProducer fresh = mock(KafkaProducer.class);
        List<KafkaProducer> created = new ArrayList<>();
        KafkaAdapter adapter = new KafkaAdapter(producers(created, broken, fresh), "host", "8080", "kafka:9092");

        for (int i = 0; i < KafkaAdapter.FAILURE_THRESHOLD; i++) {
            assertDoesNotThrow(() -> adapter.send("realm", "users.added", TYPE, null));
        }
        assertTrue(adapter.checkHealth());

        verify(broken).close(any(Duration.class));
        adapter.send("realm", "users.added", TYPE, null);
        verify(fresh).send(any(), any());
    }

    @Test
    void producerIsReplacedAfterRepeatedFailedProbes() {
        KafkaProducer broken = mock(KafkaProducer.class);
        when(broken.partitionsFor(anyString())).thenThrow(new RuntimeException("no metadata"));
        KafkaProducer fresh = mock(KafkaProducer.class);
        List<KafkaProducer> created = new ArrayList<>();
        KafkaAdapter adapter = new KafkaAdapter(producers(created, broken, fresh), "host", "8080", "kafka:9092");

        assertFalse(adapter.checkHealth());
        assertFalse(adapter.checkHealth());
        assertTrue(adapter.checkHealth());

        assertEquals(2, created.size());
        verify(broken).close(any(Duration.class));
    }

    @Test
    void replacingIsThrottled() {
        KafkaProducer first = failingProducer();
        KafkaProducer second = failingProducer();
        List<KafkaProducer> created = new ArrayList<>();
        KafkaAdapter adapter = new KafkaAdapter(producers(created, first, second, mock(KafkaProducer.class)),
                "host", "8080", "kafka:9092");

        for (int i = 0; i < KafkaAdapter.FAILURE_THRESHOLD; i++) {
            adapter.send("realm", "users.added", TYPE, null);
        }
        assertTrue(adapter.checkHealth());
        for (int i = 0; i < KafkaAdapter.FAILURE_THRESHOLD; i++) {
            adapter.send("realm", "users.added", TYPE, null);
        }
        assertFalse(adapter.checkHealth(), "second replacement must wait for the minimum interval");

        assertEquals(2, created.size());
    }

    @Test
    void missingProducerIsCreatedByHealthCheck() {
        KafkaProducer producer = mock(KafkaProducer.class);
        List<KafkaProducer> created = new ArrayList<>();
        KafkaAdapter adapter = new KafkaAdapter(producers(created, null, producer), "host", "8080", "kafka:9092");
        assertFalse(adapter.isValid());

        assertTrue(adapter.checkHealth());

        assertTrue(adapter.isValid());
    }

    @Test
    void failedReplacementKeepsOldProducer() {
        KafkaProducer broken = failingProducer();
        List<KafkaProducer> created = new ArrayList<>();
        KafkaAdapter adapter = new KafkaAdapter(producers(created, broken, null), "host", "8080", "kafka:9092");
        for (int i = 0; i < KafkaAdapter.FAILURE_THRESHOLD; i++) {
            adapter.send("realm", "users.added", TYPE, null);
        }

        assertFalse(adapter.checkHealth());

        assertTrue(adapter.isValid());
        verify(broken, never()).close(any(Duration.class));
    }

    @Test
    void disabledAdapterIsNeverHealthy() {
        KafkaAdapter adapter = KafkaAdapter.disabled();

        assertFalse(adapter.checkHealth());
        assertFalse(adapter.isValid());
    }
}
