package com.rideflow.service;

import com.rideflow.entity.DriverLocation;
import com.rideflow.entity.User;
import com.rideflow.repository.DriverLocationRepository;
import com.rideflow.repository.UserRepository;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.function.Supplier;

@Service
public class DriverLocationService {

    public record Coordinates(double latitude, double longitude) {}

    private final UserRepository userRepository;
    private final DriverLocationRepository locationRepository;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public DriverLocationService(
            UserRepository userRepository,
            DriverLocationRepository locationRepository,
            TransactionTemplate transactionTemplate) {
        this.userRepository = userRepository;
        this.locationRepository = locationRepository;
        this.transactionTemplate = transactionTemplate;
    }

    public DriverLocationService(
            UserRepository userRepository,
            DriverLocationRepository locationRepository) {
        this(userRepository, locationRepository, null);
    }

    private <T> T executeInTransaction(Supplier<T> action) {
        if (transactionTemplate != null) {
            return transactionTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    /**
     * Validates and extracts finite geographic coordinates from a request payload.
     *
     * @throws IllegalArgumentException if coordinates are missing, non-numeric, or out of range.
     */
    public Coordinates parseAndValidateCoordinates(Map<String, Object> request) {
        if (request == null) {
            throw new IllegalArgumentException("Latitude and longitude are required");
        }

        Object latitudeValue = request.get("latitude");
        Object longitudeValue = request.get("longitude");

        if (!(latitudeValue instanceof Number)
                || !(longitudeValue instanceof Number)) {
            throw new IllegalArgumentException("Latitude and longitude are required");
        }

        double latitude = ((Number) latitudeValue).doubleValue();
        double longitude = ((Number) longitudeValue).doubleValue();

        if (!Double.isFinite(latitude)
                || !Double.isFinite(longitude)
                || latitude < -90.0 || latitude > 90.0
                || longitude < -180.0 || longitude > 180.0) {
            throw new IllegalArgumentException("Invalid GPS coordinates");
        }

        return new Coordinates(latitude, longitude);
    }

    /**
     * Atomically upserts the single {@link DriverLocation} row for an online driver and
     * explicitly refreshes {@code updatedAt} even when coordinates are unchanged.
     *
     * @throws IllegalStateException if the driver is offline or no longer valid.
     */
    public DriverLocation upsertDriverLocation(Long driverId, double latitude, double longitude) {
        return executeInTransaction(() -> {
            User lockedDriver = userRepository.findByIdForUpdate(driverId).orElse(null);
            if (lockedDriver == null || lockedDriver.getRole() != User.Role.DRIVER) {
                return null;
            }

            if (!lockedDriver.isAvailable()) {
                throw new IllegalStateException("Go online to share your location");
            }

            DriverLocation location = locationRepository
                    .findByDriverId(driverId)
                    .orElseGet(DriverLocation::new);

            location.setDriver(lockedDriver);
            location.setLatitude(latitude);
            location.setLongitude(longitude);
            // Explicitly set updatedAt so stationary GPS heartbeats still mark the row dirty.
            location.setUpdatedAt(LocalDateTime.now());

            return locationRepository.save(location);
        });
    }
}
