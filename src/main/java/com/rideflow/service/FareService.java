package com.rideflow.service;

import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class FareService {

    public static final String CURRENCY = "INR";

    public enum VehicleType {
        AUTO("Auto", 30.0, 9.0, 1.0, 35.0),
        STANDARD("Standard", 40.0, 12.0, 0.0, 50.0),
        SEDAN("Sedan", 55.0, 15.0, 2.0, 75.0),
        SUV("SUV", 75.0, 19.0, 2.5, 100.0);

        private final String displayName;
        private final double baseFare;
        private final double ratePerKm;
        private final double ratePerMinute;
        private final double minimumFare;

        VehicleType(
                String displayName,
                double baseFare,
                double ratePerKm,
                double ratePerMinute,
                double minimumFare) {
            this.displayName = displayName;
            this.baseFare = baseFare;
            this.ratePerKm = ratePerKm;
            this.ratePerMinute = ratePerMinute;
            this.minimumFare = minimumFare;
        }

        public String getDisplayName() {
            return displayName;
        }

        public double getBaseFare() {
            return baseFare;
        }

        public double getRatePerKm() {
            return ratePerKm;
        }

        public double getRatePerMinute() {
            return ratePerMinute;
        }

        public double getMinimumFare() {
            return minimumFare;
        }

        public static VehicleType fromValue(String rawValue) {
            if (rawValue == null || rawValue.isBlank()) {
                return STANDARD;
            }
            String normalized = rawValue.trim().toUpperCase(Locale.ROOT);
            for (VehicleType type : values()) {
                if (type.name().equals(normalized)) {
                    return type;
                }
            }
            throw new IllegalArgumentException(
                    "Unsupported vehicle type: " + rawValue + ". Supported types: AUTO, STANDARD, SEDAN, SUV"
            );
        }
    }

    public record FareBreakdown(
            String vehicleType,
            String vehicleLabel,
            double distanceKm,
            double durationMinutes,
            double baseFare,
            double ratePerKm,
            double distanceFare,
            double ratePerMinute,
            double timeFare,
            double minimumFare,
            double minimumFareAdjustment,
            double totalFare,
            String currency) {

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("vehicleType", vehicleType);
            map.put("vehicleLabel", vehicleLabel);
            map.put("distanceKm", distanceKm);
            map.put("durationMinutes", durationMinutes);
            map.put("baseFare", baseFare);
            map.put("ratePerKm", ratePerKm);
            map.put("distanceFare", distanceFare);
            map.put("ratePerMinute", ratePerMinute);
            map.put("timeFare", timeFare);
            map.put("minimumFare", minimumFare);
            map.put("minimumFareAdjustment", minimumFareAdjustment);
            map.put("totalFare", totalFare);
            map.put("currency", currency);
            return map;
        }
    }

    private static double roundCurrency(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    public FareBreakdown calculateFareBreakdown(
            double distanceKm,
            double durationMinutes,
            VehicleType vehicleType) {

        if (!Double.isFinite(distanceKm) || distanceKm <= 0) {
            throw new IllegalArgumentException(
                    "Distance must be greater than zero"
            );
        }

        if (!Double.isFinite(durationMinutes) || durationMinutes < 0) {
            throw new IllegalArgumentException(
                    "Duration must be zero or greater"
            );
        }

        VehicleType effectiveType = vehicleType != null ? vehicleType : VehicleType.STANDARD;

        double roundedDistanceKm = roundCurrency(distanceKm);
        double roundedDurationMinutes = roundCurrency(durationMinutes);

        double baseFare = roundCurrency(effectiveType.getBaseFare());
        double ratePerKm = effectiveType.getRatePerKm();
        double ratePerMinute = effectiveType.getRatePerMinute();
        double minimumFare = roundCurrency(effectiveType.getMinimumFare());

        double distanceFare = roundCurrency(distanceKm * ratePerKm);
        double timeFare = roundCurrency(durationMinutes * ratePerMinute);
        double subtotal = roundCurrency(baseFare + distanceFare + timeFare);
        double totalFare = roundCurrency(Math.max(subtotal, minimumFare));
        double minimumFareAdjustment = roundCurrency(Math.max(0.0, totalFare - subtotal));

        return new FareBreakdown(
                effectiveType.name(),
                effectiveType.getDisplayName(),
                roundedDistanceKm,
                roundedDurationMinutes,
                baseFare,
                ratePerKm,
                distanceFare,
                ratePerMinute,
                timeFare,
                minimumFare,
                minimumFareAdjustment,
                totalFare,
                CURRENCY
        );
    }

    public Map<String, Object> calculateFare(double distanceKm) {
        return calculateFareBreakdown(distanceKm, 0.0, VehicleType.STANDARD).toMap();
    }

    public Map<String, Object> calculateFare(
            double distanceKm,
            double durationMinutes,
            VehicleType vehicleType) {
        return calculateFareBreakdown(distanceKm, durationMinutes, vehicleType).toMap();
    }

    public List<Map<String, Object>> getSupportedVehicleRates() {
        return Arrays.stream(VehicleType.values())
                .map(type -> {
                    Map<String, Object> rate = new LinkedHashMap<>();
                    rate.put("vehicleType", type.name());
                    rate.put("vehicleLabel", type.getDisplayName());
                    rate.put("baseFare", type.getBaseFare());
                    rate.put("ratePerKm", type.getRatePerKm());
                    rate.put("ratePerMinute", type.getRatePerMinute());
                    rate.put("minimumFare", type.getMinimumFare());
                    rate.put("currency", CURRENCY);
                    return rate;
                })
                .toList();
    }
}
