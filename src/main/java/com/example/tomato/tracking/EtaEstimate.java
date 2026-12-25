package com.example.tomato.tracking;

public record EtaEstimate(
        Integer etaMinutes,
        boolean available,
        String reason,
        Double distanceKm
) {
    public static EtaEstimate unavailable(String reason) {
        return new EtaEstimate(null, false, reason, null);
    }

    public static EtaEstimate of(int minutes, double distanceKm, String reason) {
        return new EtaEstimate(Math.max(0, minutes), true, reason, distanceKm);
    }
}
