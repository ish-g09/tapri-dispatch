package dev.tapri.dispatch.tracking;

import dev.tapri.dispatch.riders.LocationStore;

/**
 * Haversine ETA tuned for city traffic (~18 km/h baseline) with per-restaurant prep time
 * and graceful handling of brief GPS gaps (under flyovers / basements).
 */
public final class EtaCalculator {
    private static final double DEFAULT_SPEED_KMH = 18.0;
    private static final double MIN_SPEED_KMH = 6.0;
    private static final double MAX_SPEED_KMH = 50.0;
    public static final long STALE_AFTER_MS = 20_000;

    private EtaCalculator() {}

    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    public static double effectiveSpeed(LocationStore.Last loc) {
        if (loc == null || loc.speed() == null) return DEFAULT_SPEED_KMH;
        // Blend observed speed with city baseline so a single red-light ping doesn't blow up the ETA.
        double clamped = Math.max(MIN_SPEED_KMH, Math.min(MAX_SPEED_KMH, loc.speed()));
        return 0.6 * DEFAULT_SPEED_KMH + 0.4 * clamped;
    }

    public static boolean isStale(LocationStore.Last loc) {
        return loc != null && (System.currentTimeMillis() - loc.ts()) > STALE_AFTER_MS;
    }

    public static int estimateSeconds(
            String status,
            double restLat, double restLng,
            double dropLat, double dropLng,
            LocationStore.Last riderLoc,
            int avgPrepSeconds) {
        if ("DELIVERED".equals(status) || "CANCELLED".equals(status)) return 0;

        double speed = effectiveSpeed(riderLoc);
        double restToDropSec = (haversineKm(restLat, restLng, dropLat, dropLng) / speed) * 3600.0;

        return switch (status) {
            case "PLACED", "ACCEPTED" -> (int) Math.round(Math.max(120, avgPrepSeconds) + restToDropSec);
            case "READY" -> {
                if (riderLoc != null) {
                    double riderToRestSec = (haversineKm(riderLoc.lat(), riderLoc.lng(), restLat, restLng) / speed) * 3600.0;
                    yield (int) Math.round(Math.max(60, riderToRestSec + 90 + restToDropSec));
                }
                // Waiting for a rider to be assigned
                yield (int) Math.round(180 + restToDropSec);
            }
            case "PICKED_UP" -> {
                if (riderLoc != null) {
                    double toDropSec = (haversineKm(riderLoc.lat(), riderLoc.lng(), dropLat, dropLng) / speed) * 3600.0;
                    yield (int) Math.round(Math.max(60, toDropSec));
                }
                yield (int) Math.round(Math.max(60, restToDropSec));
            }
            default -> (int) Math.round(Math.max(60, restToDropSec));
        };
    }
}
