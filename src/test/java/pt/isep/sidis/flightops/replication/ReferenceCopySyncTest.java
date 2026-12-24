package pt.isep.sidis.flightops.replication;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import pt.isep.sidis.flightops.api.InternalCopiesController;
import pt.isep.sidis.flightops.clients.AircraftInfo;
import pt.isep.sidis.flightops.clients.AirportInfo;
import pt.isep.sidis.flightops.clients.LocalAircraftCopy;
import pt.isep.sidis.flightops.clients.LocalRouteCopy;
import pt.isep.sidis.flightops.clients.ReferenceCopies;
import pt.isep.sidis.flightops.clients.RouteInfo;
import pt.isep.sidis.flightops.peers.PeerClient;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** A new instance takes over its peers' copies. The built-in data (the REST API here) doesn't know CS-NEW or r-new. */
@SpringBootTest(properties = {
        "flightops.messaging.enabled=true",
        "spring.rabbitmq.port=1",
        "flightops.messaging.relay-interval-ms=3600000"
})
@ActiveProfiles("stub")
class ReferenceCopySyncTest {

    @MockBean PeerClient peers;
    @Autowired ReferenceCopySync sync;
    @Autowired InternalCopiesController endpoint;
    @Autowired LocalAircraftCopy aircraft;
    @Autowired LocalRouteCopy routes;
    @Autowired ObjectMapper json;

    private final Instant t = Instant.parse("2026-12-24T03:00:00Z");

    private void peerHas(String status, Instant asOf) throws Exception {
        ReferenceCopies copies = new ReferenceCopies(
                List.of(new ReferenceCopies.Aircraft(
                        new AircraftInfo("CS-NEW", status, "A320neo", 6300, 24000, 160, "CAT_C", 2100), asOf)),
                List.of(new ReferenceCopies.Airport(new AirportInfo("AAA", "OPERATIONAL", List.of("A320neo")), asOf),
                        new ReferenceCopies.Airport(new AirportInfo("BBB", "OPERATIONAL", List.of("A320neo")), asOf)),
                List.of(new ReferenceCopies.Route(new RouteInfo("r-new", "ACTIVE", 280, 500, 100,
                        new AirportInfo("AAA", null, null), new AirportInfo("BBB", null, null)), asOf)));
        Map<String, Object> answers = new HashMap<>();
        answers.put("instance2", json.readValue(json.writeValueAsString(copies), ReferenceCopies.class));   // as sent
        answers.put("instance3", null);                                                                     // down
        when(peers.getFromEach(anyString(), any())).thenReturn(answers);
    }

    @Test
    void aNewInstanceKnowsWhatItsPeersKnowAndOnlyNewerCopiesReplaceItsOwn() throws Exception {
        peerHas("AVAILABLE", t);
        assertThat(sync.syncOnce()).isEqualTo(4);

        assertThat(aircraft.getAircraft("CS-NEW")).isEqualTo(
                new AircraftInfo("CS-NEW", "AVAILABLE", "A320neo", 6300, 24000, 160, "CAT_C", 2100));
        assertThat(routes.getRoute("r-new").destination().isCertifiedFor("A320neo")).isTrue();

        assertThat(sync.syncOnce()).isZero();                 // the same copies: nothing to do

        peerHas("INACTIVE", t.minusSeconds(60));
        assertThat(sync.syncOnce()).isZero();                 // older than what is here
        assertThat(aircraft.getAircraft("CS-NEW").status()).isEqualTo("AVAILABLE");

        peerHas("UNDER_MAINTENANCE", t.plusSeconds(60));
        assertThat(sync.syncOnce()).isEqualTo(4);
        assertThat(aircraft.getAircraft("CS-NEW").status()).isEqualTo("UNDER_MAINTENANCE");

        // and it hands them on to the next new instance
        assertThat(endpoint.copies().aircraft()).anySatisfy(c -> {
            assertThat(c.data().registrationNumber()).isEqualTo("CS-NEW");
            assertThat(c.asOf()).isEqualTo(t.plusSeconds(60));
        });
        assertThat(endpoint.copies().routes()).anySatisfy(r ->
                assertThat(r.data().origin().iataCode()).isEqualTo("AAA"));
    }
}
