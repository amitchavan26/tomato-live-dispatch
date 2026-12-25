package com.example.tomato.tracking;

import com.example.tomato.order.Order;
import com.example.tomato.order.OrderStatus;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderLocationResponse;
import com.example.tomato.rider.RiderLocationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
public class EtaService {

    private static final double EARTH_RADIUS_KM = 6371.0;

    private final RiderLocationService riderLocationService;
    private final double averageSpeedKmh;

    @Autowired
    public EtaService(
            RiderLocationService riderLocationService,
            @Value("${eta.average-speed-kmh:20.0}") double averageSpeedKmh) {
        if (averageSpeedKmh <= 0.0 || !Double.isFinite(averageSpeedKmh)) {
            throw new IllegalArgumentException("ETA average speed must be positive");
        }
        this.riderLocationService = riderLocationService;
        this.averageSpeedKmh = averageSpeedKmh;
    }

    public EtaEstimate calculateEta(Order order) {
        OrderStatus status = order.getStatus();
        Rider rider = order.getRider();
        Restaurant restaurant = order.getRestaurant();
        Double restLat = restaurant != null ? restaurant.getLatitude() : null;
        Double restLng = restaurant != null ? restaurant.getLongitude() : null;
        Double custLat = order.getCustomerLatitude();
        Double custLng = order.getCustomerLongitude();

        if (rider == null) {
            return calculateEta(status, false, restLat, restLng, custLat, custLng, null, null, false);
        }

        Optional<RiderLocationResponse> locationOpt = riderLocationService.getLatestLocation(rider.getId());
        if (locationOpt.isEmpty()) {
            return calculateEta(status, true, restLat, restLng, custLat, custLng, null, null, false);
        }
        RiderLocationResponse loc = locationOpt.get();
        return calculateEta(status, true, restLat, restLng, custLat, custLng, loc.lat(), loc.lng(), loc.online());
    }

    public EtaEstimate calculateEta(
            OrderStatus status,
            boolean hasRider,
            Double restLat,
            Double restLng,
            Double custLat,
            Double custLng,
            Double riderLat,
            Double riderLng,
            boolean riderOnline) {

        if (status == null) {
            return EtaEstimate.unavailable("Order status unavailable");
        }

        switch (status) {
            case PLACED -> {
                return EtaEstimate.unavailable("Order has not been accepted yet");
            }
            case ACCEPTED -> {
                if (!hasRider) {
                    return EtaEstimate.unavailable("Order is being prepared; waiting for rider assignment");
                }
                return estimateThroughRestaurant(restLat, restLng, custLat, custLng, riderLat, riderLng, riderOnline);
            }
            case READY -> {
                if (!hasRider) {
                    return EtaEstimate.unavailable("Waiting for rider assignment");
                }
                return estimateThroughRestaurant(restLat, restLng, custLat, custLng, riderLat, riderLng, riderOnline);
            }
            case PICKED_UP -> {
                if (!hasRider) {
                    return EtaEstimate.unavailable("Assigned rider unavailable");
                }
                if (!riderOnline) {
                    return EtaEstimate.unavailable("Assigned rider is currently offline");
                }
                if (!isFiniteCoord(riderLat, riderLng) || !isFiniteCoord(custLat, custLng)) {
                    return EtaEstimate.unavailable("Location coordinates unavailable");
                }
                double distKm = haversineKm(riderLat, riderLng, custLat, custLng);
                int minutes = toEtaMinutes(distKm);
                return EtaEstimate.of(minutes, round2(distKm), "Straight-line estimate from rider to customer");
            }
            case DELIVERED -> {
                return EtaEstimate.of(0, 0.0, "Order has been delivered");
            }
            case CANCELLED -> {
                return EtaEstimate.unavailable("Order has been cancelled");
            }
        }
        return EtaEstimate.unavailable("ETA unavailable");
    }

    private EtaEstimate estimateThroughRestaurant(
            Double restLat, Double restLng,
            Double custLat, Double custLng,
            Double riderLat, Double riderLng,
            boolean riderOnline) {
        if (!riderOnline) {
            return EtaEstimate.unavailable("Assigned rider is currently offline");
        }
        if (!isFiniteCoord(riderLat, riderLng) || !isFiniteCoord(restLat, restLng) || !isFiniteCoord(custLat, custLng)) {
            return EtaEstimate.unavailable("Location coordinates unavailable");
        }
        double toRestaurant = haversineKm(riderLat, riderLng, restLat, restLng);
        double toCustomer = haversineKm(restLat, restLng, custLat, custLng);
        double totalKm = toRestaurant + toCustomer;
        int minutes = toEtaMinutes(totalKm);
        return EtaEstimate.of(minutes, round2(totalKm), "Straight-line estimate via restaurant pickup");
    }

    public int toEtaMinutes(double distanceKm) {
        if (distanceKm <= 0.0 || !Double.isFinite(distanceKm)) {
            return 0;
        }
        return Math.max(0, (int) Math.ceil((distanceKm / averageSpeedKmh) * 60.0));
    }

    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2.0) * Math.sin(dLng / 2.0);
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
        return EARTH_RADIUS_KM * c;
    }

    private static boolean isFiniteCoord(Double lat, Double lng) {
        return lat != null && lng != null && Double.isFinite(lat) && Double.isFinite(lng);
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
