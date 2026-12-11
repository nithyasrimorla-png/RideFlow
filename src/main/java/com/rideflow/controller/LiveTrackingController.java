
package com.rideflow.controller;

import com.rideflow.entity.DriverLocation;
import com.rideflow.entity.Ride;
import com.rideflow.entity.User;
import com.rideflow.repository.DriverLocationRepository;
import com.rideflow.repository.RideRepository;
import com.rideflow.repository.UserRepository;
import com.rideflow.service.DriverLocationService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/tracking")
@CrossOrigin(origins = "http://localhost:5173")
public class LiveTrackingController {

    private final DriverLocationRepository locationRepository;
    private final RideRepository rideRepository;
    private final UserRepository userRepository;
    private final DriverLocationService driverLocationService;

    @Autowired
    public LiveTrackingController(
            DriverLocationRepository locationRepository,
            RideRepository rideRepository,
            UserRepository userRepository,
            DriverLocationService driverLocationService) {

        this.locationRepository = locationRepository;
        this.rideRepository = rideRepository;
        this.userRepository = userRepository;
        this.driverLocationService = driverLocationService;
    }

    public LiveTrackingController(
            DriverLocationRepository locationRepository,
            RideRepository rideRepository,
            UserRepository userRepository) {

        this(
                locationRepository,
                rideRepository,
                userRepository,
                new DriverLocationService(userRepository, locationRepository)
        );
    }

    private Long getAuthenticatedUserId(Jwt jwt) {
        try {
            return Long.parseLong(jwt.getSubject());
        } catch (NumberFormatException | NullPointerException exception) {
            throw new IllegalStateException("Invalid authenticated user ID");
        }
    }

    private String getAuthenticatedRole(Jwt jwt) {
        return jwt.getClaimAsString("role");
    }

    private ResponseEntity<?> forbidden(String message) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Map.of("message", message));
    }

    @PostMapping("/rides/{rideId}/drivers/{driverId}/location")
    public ResponseEntity<?> updateDriverLocation(
            @PathVariable Long rideId,
            @PathVariable Long driverId,
            @RequestBody Map<String, Object> request,
            @AuthenticationPrincipal Jwt jwt) {

        // Only authenticated drivers can share GPS coordinates.
        if (!"DRIVER".equals(getAuthenticatedRole(jwt))) {
            return forbidden("Only drivers can share their location.");
        }

        // A driver cannot send GPS coordinates using another driver's ID.
        if (!driverId.equals(getAuthenticatedUserId(jwt))) {
            return forbidden("You can only share your own location.");
        }

        DriverLocationService.Coordinates coords;
        try {
            coords = driverLocationService.parseAndValidateCoordinates(request);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", e.getMessage()));
        }

        User driver = userRepository.findById(driverId)
                .orElse(null);

        if (driver == null || driver.getRole() != User.Role.DRIVER) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Driver not found"));
        }

        if (!driver.isAvailable()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of(
                            "message",
                            "Go online to share your location"
                    ));
        }

        Ride ride = rideRepository.findById(rideId)
                .orElse(null);

        if (ride == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Ride not found"));
        }

        if (ride.getDriver() == null
                || !ride.getDriver().getId().equals(driverId)) {

            return forbidden("This ride is not assigned to you.");
        }

        if (ride.getStatus() != Ride.RideStatus.ACCEPTED
                && ride.getStatus() != Ride.RideStatus.ONGOING) {

            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of(
                            "message",
                            "Location sharing is unavailable for this ride"
                    ));
        }

        DriverLocation savedLocation;
        try {
            savedLocation = driverLocationService.upsertDriverLocation(
                    driverId,
                    coords.latitude(),
                    coords.longitude()
            );
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", e.getMessage()));
        }

        if (savedLocation == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Driver not found"));
        }

        return ResponseEntity.ok(Map.of(
                "message", "Driver location updated successfully",
                "rideId", rideId,
                "driverId", driverId,
                "latitude", savedLocation.getLatitude(),
                "longitude", savedLocation.getLongitude(),
                "updatedAt", savedLocation.getUpdatedAt().toString()
        ));
    }

    @GetMapping("/rides/{rideId}/riders/{riderId}/driver-location")
    public ResponseEntity<?> getDriverLocation(
            @PathVariable Long rideId,
            @PathVariable Long riderId,
            @AuthenticationPrincipal Jwt jwt) {

        // Only authenticated riders can retrieve live driver locations.
        if (!"RIDER".equals(getAuthenticatedRole(jwt))) {
            return forbidden("Only riders can access live ride tracking.");
        }

        // A rider cannot use another rider's ID to retrieve tracking data.
        if (!riderId.equals(getAuthenticatedUserId(jwt))) {
            return forbidden("You can only track your own rides.");
        }

        Ride ride = rideRepository.findById(rideId)
                .orElse(null);

        if (ride == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Ride not found"));
        }

        if (ride.getRider() == null
                || !ride.getRider().getId().equals(riderId)) {

            return forbidden("You are not authorized to track this ride.");
        }

        if (ride.getStatus() != Ride.RideStatus.ACCEPTED
                && ride.getStatus() != Ride.RideStatus.ONGOING) {

            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of(
                            "message",
                            "Live tracking is unavailable for this ride"
                    ));
        }

        if (ride.getDriver() == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of(
                            "message",
                            "No driver assigned to this ride"
                    ));
        }

        Long driverId = ride.getDriver().getId();

        DriverLocation location = locationRepository
                .findByDriverId(driverId)
                .orElse(null);

        if (location == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of(
                            "message",
                            "Driver location is not available yet"
                    ));
        }

        return ResponseEntity.ok(Map.of(
                "rideId", rideId,
                "driverId", driverId,
                "driverName", ride.getDriver().getName(),
                "latitude", location.getLatitude(),
                "longitude", location.getLongitude(),
                "updatedAt", location.getUpdatedAt().toString(),
                "rideStatus", ride.getStatus().toString()
        ));
    }
}
