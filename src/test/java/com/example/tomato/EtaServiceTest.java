package com.example.tomato;

import com.example.tomato.order.OrderStatus;
import com.example.tomato.rider.RiderLocationService;
import com.example.tomato.tracking.EtaEstimate;
import com.example.tomato.tracking.EtaService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;

class EtaServiceTest {

    private final RiderLocationService mockLocationService = Mockito.mock(RiderLocationService.class);
    private final EtaService etaService = new EtaService(mockLocationService, 20.0);

    @Test
    void haversineKm_knownCoordinates_returnsSensibleDistance() {
        // ~1.57 km apart in Pune
        double dist = EtaService.haversineKm(18.5204, 73.8567, 18.5345, 73.8567);
        assertThat(dist).isBetween(1.4, 1.7);
        assertThat(EtaService.haversineKm(18.5204, 73.8567, 18.5204, 73.8567)).isZero();
    }

    @Test
    void etaRules_handleAllOrderStatesAndEdgeCases() {
        assertThat(etaService.calculateEta(OrderStatus.PLACED, false, 18.52, 73.85, 18.53, 73.86, null, null, false).available()).isFalse();
        assertThat(etaService.calculateEta(OrderStatus.ACCEPTED, false, 18.52, 73.85, 18.53, 73.86, null, null, false).available()).isFalse();
        assertThat(etaService.calculateEta(OrderStatus.READY, false, 18.52, 73.85, 18.53, 73.86, null, null, false).available()).isFalse();
        assertThat(etaService.calculateEta(OrderStatus.CANCELLED, false, 18.52, 73.85, 18.53, 73.86, null, null, false).available()).isFalse();

        EtaEstimate delivered = etaService.calculateEta(OrderStatus.DELIVERED, true, 18.52, 73.85, 18.53, 73.86, null, null, false);
        assertThat(delivered.available()).isTrue();
        assertThat(delivered.etaMinutes()).isZero();

        // Offline rider -> unavailable ETA
        EtaEstimate offline = etaService.calculateEta(OrderStatus.PICKED_UP, true, 18.52, 73.85, 18.53, 73.86, 18.525, 73.855, false);
        assertThat(offline.available()).isFalse();
        assertThat(offline.etaMinutes()).isNull();

        // Missing coordinates -> unavailable ETA
        EtaEstimate missingCoord = etaService.calculateEta(OrderStatus.PICKED_UP, true, 18.52, 73.85, null, null, 18.525, 73.855, true);
        assertThat(missingCoord.available()).isFalse();
        assertThat(missingCoord.etaMinutes()).isNull();

        // READY with online rider -> rider->restaurant + restaurant->customer
        EtaEstimate readyEta = etaService.calculateEta(OrderStatus.READY, true, 18.5204, 73.8567, 18.5404, 73.8567, 18.5104, 73.8567, true);
        assertThat(readyEta.available()).isTrue();
        assertThat(readyEta.etaMinutes()).isPositive();

        // PICKED_UP moving closer decreases ETA
        EtaEstimate farEta = etaService.calculateEta(OrderStatus.PICKED_UP, true, 18.5204, 73.8567, 18.5804, 73.8567, 18.5204, 73.8567, true);
        EtaEstimate nearEta = etaService.calculateEta(OrderStatus.PICKED_UP, true, 18.5204, 73.8567, 18.5804, 73.8567, 18.5704, 73.8567, true);
        assertThat(farEta.etaMinutes()).isGreaterThan(nearEta.etaMinutes());
        assertThat(nearEta.etaMinutes()).isGreaterThanOrEqualTo(0);
    }
}
