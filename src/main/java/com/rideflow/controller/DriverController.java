
package com.rideflow.controller;

import com.rideflow.entity.DriverLocation;
import com.rideflow.entity.User;
import com.rideflow.entity.Ride;
import com.rideflow.repository.UserRepository;
import com.rideflow.repository.RideRepository;
import com.rideflow.service.DriverAssignmentService;
import com.rideflow.service.DriverLocationService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

@RestController
@RequestMapping("/api/drivers")
@CrossOrigin(origins = "http://localhost:5173")
public class DriverController {

    private static final List<Ride.RideStatus> ACTIVE_STATUSES =
            List.of(
                    Ride.RideStatus.ACCEPTED,
                    Ride.RideStatus.ONGOING
            );

    private final UserRepository userRepository;
    private final RideRepository rideRepository;
    private final DriverAssignmentService driverAssignmentService;
    private final DriverLocationService driverLocationService;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public DriverController(
            UserRepository userRepository,
            RideRepository rideRepository,
            DriverAssignmentService driverAssignmentService,
            DriverLocationService driverLocationService,
            TransactionTemplate transactionTemplate) {

        this.userRepository = userRepository;
        this.rideRepository = rideRepository;
        this.driverAssignmentService = driverAssignmentService;
        this.driverLocationService = driverLocationService;
        this.transactionTemplate = transactionTemplate;
    }

    public DriverController(
            UserRepository userRepository,
            RideRepository rideRepository,
            DriverAssignmentService driverAssignmentService,
            TransactionTemplate transactionTemplate) {

        this(userRepository, rideRepository, driverAssignmentService, null, transactionTemplate);
    }

    public DriverController(
            UserRepository userRepository,
            RideRepository rideRepository,
            DriverAssignmentService driverAssignmentService) {

        this(userRepository, rideRepository, driverAssignmentService, null, null);
    }

    private <T> T executeInTransaction(Supplier<T> action) {
        if (transactionTemplate != null) {
            return transactionTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    private Long getAuthenticatedUserId(Jwt jwt) {
        try {
            return Long.parseLong(jwt.getSubject());
        } catch (NumberFormatException | NullPointerException exception) {
            throw new IllegalStateException("Invalid authenticated user ID");
        }
    }

    private String getAuthenticatedRole(Jwt jwt) {
        return jwt != null ? jwt.getClaimAsString("role") : null;
    }

    private boolean isDriver(Jwt jwt) {
        return "DRIVER".equals(getAuthenticatedRole(jwt));
    }

    private ResponseEntity<?> forbidden(String message) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Map.of("message", message));
    }

    private record AvailabilityUpdateResult(ResponseEntity<?> errorResponse, User driver) {}

    // Update driver availability and automatically assign pending rides.
    @PutMapping("/{driverId}/availability")
    public ResponseEntity<?> updateAvailability(
            @PathVariable Long driverId,
            @RequestBody Map<String, Boolean> request,
            @AuthenticationPrincipal Jwt jwt) {

        if (!isDriver(jwt)) {
            return forbidden("Only drivers can update availability.");
        }

        if (!driverId.equals(getAuthenticatedUserId(jwt))) {
            return forbidden("You can only update your own availability.");
        }

        Boolean available = request.get("available");

        if (available == null) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", "Availability status is required"));
        }

        // Commit the availability change in TX1 and release the driver row lock
        // before dispatching pending rides in TX2, eliminating lock-order inversion.
        AvailabilityUpdateResult updateResult = executeInTransaction(() -> {
            User lockedDriver = userRepository.findByIdForUpdate(driverId)
                    .orElse(null);

            if (lockedDriver == null
                    || lockedDriver.getRole() != User.Role.DRIVER) {
                return new AvailabilityUpdateResult(
                        ResponseEntity.status(HttpStatus.NOT_FOUND)
                                .body(Map.of("message", "Driver not found")),
                        null
                );
            }

            boolean busy = rideRepository.existsByDriverIdAndStatusIn(
                    driverId,
                    ACTIVE_STATUSES
            );

            if (!available && busy) {
                return new AvailabilityUpdateResult(
                        ResponseEntity.status(HttpStatus.CONFLICT)
                                .body(Map.of(
                                        "message",
                                        "Complete or cancel your active ride before going offline.",
                                        "workStatus",
                                        "BUSY"
                                )),
                        null
                );
            }

            lockedDriver.setAvailable(available);
            User savedDriver = userRepository.save(lockedDriver);
            return new AvailabilityUpdateResult(null, savedDriver);
        });

        if (updateResult.errorResponse() != null) {
            return updateResult.errorResponse();
        }

        User driver = updateResult.driver();

        // Assign the oldest pending ride when the driver comes online.
        Ride assignedRide = available
                ? driverAssignmentService.assignOldestPendingRide(driverId)
                : null;

        // Determine the triggering driver's actual work status.
        // With proximity-aware dispatch, assignedRide may have been given to a
        // *different* (nearer) driver. Re-check the ride table so we report the
        // triggering driver's real state rather than inferring it from assignedRide.
        User currentDriver = userRepository.findById(driverId).orElse(driver);
        boolean isCurrentlyAvailable = currentDriver.isAvailable();
        String workStatus;
        if (!isCurrentlyAvailable) {
            workStatus = "OFFLINE";
        } else {
            boolean nowBusy = rideRepository.existsByDriverIdAndStatusIn(
                    driverId, ACTIVE_STATUSES);
            workStatus = nowBusy ? "BUSY" : "AVAILABLE";
        }

        String message = assignedRide != null
                ? "Driver is online and a pending ride has been assigned"
                : "Driver availability updated successfully";

        if (assignedRide != null) {
            return ResponseEntity.ok(
                    Map.of(
                            "message", message,
                            "driverId", currentDriver.getId(),
                            "available", isCurrentlyAvailable,
                            "status", isCurrentlyAvailable ? "ONLINE" : "OFFLINE",
                            "workStatus", workStatus,
                            "assignedRideId", assignedRide.getId(),
                            "assignedRideStatus",
                            assignedRide.getStatus().toString()
                    )
            );
        }

        return ResponseEntity.ok(
                Map.of(
                        "message", message,
                        "driverId", currentDriver.getId(),
                        "available", isCurrentlyAvailable,
                        "status", isCurrentlyAvailable ? "ONLINE" : "OFFLINE",
                        "workStatus", workStatus
                )
        );
    }

    // Update authenticated online driver's GPS location (including when idle without an active ride).
    @RequestMapping(
            value = "/{driverId}/location",
            method = {RequestMethod.PUT, RequestMethod.POST}
    )
    public ResponseEntity<?> updateDriverLocation(
            @PathVariable Long driverId,
            @RequestBody Map<String, Object> request,
            @AuthenticationPrincipal Jwt jwt) {

        if (!isDriver(jwt)) {
            return forbidden("Only drivers can share their location.");
        }

        if (!driverId.equals(getAuthenticatedUserId(jwt))) {
            return forbidden("You can only share your own location.");
        }

        if (driverLocationService == null) {
            throw new IllegalStateException("DriverLocationService is not configured");
        }

        DriverLocationService.Coordinates coords;
        try {
            coords = driverLocationService.parseAndValidateCoordinates(request);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", e.getMessage()));
        }

        User driver = userRepository.findById(driverId).orElse(null);

        if (driver == null || driver.getRole() != User.Role.DRIVER) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Driver not found"));
        }

        if (!driver.isAvailable()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "Go online to share your location"));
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

        // If the driver is idle online, fresh GPS may unlock waiting coordinate-based rides.
        Ride assignedRide = null;
        if (!rideRepository.existsByDriverIdAndStatusIn(driverId, ACTIVE_STATUSES)) {
            assignedRide = driverAssignmentService.assignOldestPendingRide(driverId);
        }

        Map<String, Object> response = new HashMap<>();
        response.put("message", "Driver location updated successfully");
        response.put("driverId", driverId);
        response.put("latitude", savedLocation.getLatitude());
        response.put("longitude", savedLocation.getLongitude());
        response.put("updatedAt", savedLocation.getUpdatedAt().toString());

        if (assignedRide != null) {
            response.put("assignedRideId", assignedRide.getId());
            response.put("assignedRideStatus", assignedRide.getStatus().toString());
        }

        return ResponseEntity.ok(response);
    }

    // Get authenticated driver's availability.
    @GetMapping("/{driverId}/availability")
    public ResponseEntity<?> getAvailability(
            @PathVariable Long driverId,
            @AuthenticationPrincipal Jwt jwt) {

        if (!isDriver(jwt)) {
            return forbidden("Only drivers can view driver availability.");
        }

        if (!driverId.equals(getAuthenticatedUserId(jwt))) {
            return forbidden("You can only view your own availability.");
        }

        User driver = userRepository.findById(driverId).orElse(null);

        if (driver == null
                || driver.getRole() != User.Role.DRIVER) {

            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Driver not found"));
        }

        boolean busy = rideRepository.existsByDriverIdAndStatusIn(
                driverId,
                ACTIVE_STATUSES
        );

        String workStatus = !driver.isAvailable()
                ? "OFFLINE"
                : busy ? "BUSY" : "AVAILABLE";

        return ResponseEntity.ok(
                Map.of(
                        "driverId", driver.getId(),
                        "name", driver.getName(),
                        "available", driver.isAvailable(),
                        "status", driver.isAvailable() ? "ONLINE" : "OFFLINE",
                        "workStatus", workStatus
                )
        );
    }

    // Get available online drivers.
    @GetMapping("/available")
    public ResponseEntity<?> getAvailableDrivers(
            @AuthenticationPrincipal Jwt jwt) {

        String role = getAuthenticatedRole(jwt);

        if (!"RIDER".equals(role) && !"DRIVER".equals(role)) {
            return forbidden("You are not authorized to view available drivers.");
        }

        List<User> onlineDrivers = userRepository.findByRoleAndAvailable(
                User.Role.DRIVER,
                true
        );

        List<Map<String, Object>> response = onlineDrivers.stream()
                .filter(driver ->
                        !rideRepository.existsByDriverIdAndStatusIn(
                                driver.getId(),
                                ACTIVE_STATUSES
                        )
                )
                .map(driver -> Map.<String, Object>of(
                        "driverId", driver.getId(),
                        "name", driver.getName(),
                        "phone", driver.getPhone() == null
                                ? ""
                                : driver.getPhone(),
                        "available", true,
                        "status", "ONLINE",
                        "workStatus", "AVAILABLE"
                ))
                .toList();

        return ResponseEntity.ok(
                Map.of(
                        "totalAvailableDrivers", response.size(),
                        "drivers", response
                )
        );
    }

    // Get authenticated driver's dashboard.
    @GetMapping("/{driverId}/dashboard")
    public ResponseEntity<?> getDriverDashboard(
            @PathVariable Long driverId,
            @AuthenticationPrincipal Jwt jwt) {

        if (!isDriver(jwt)) {
            return forbidden("Only drivers can access the driver dashboard.");
        }

        if (!driverId.equals(getAuthenticatedUserId(jwt))) {
            return forbidden("You can only access your own dashboard.");
        }

        User driver = userRepository.findById(driverId).orElse(null);

        if (driver == null
                || driver.getRole() != User.Role.DRIVER) {

            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Driver not found"));
        }

        long totalRides = rideRepository.countByDriverId(driverId);

        long completedRides = rideRepository.countByDriverIdAndStatus(
                driverId,
                Ride.RideStatus.COMPLETED
        );

        long acceptedRides = rideRepository.countByDriverIdAndStatus(
                driverId,
                Ride.RideStatus.ACCEPTED
        );

        long ongoingRides = rideRepository.countByDriverIdAndStatus(
                driverId,
                Ride.RideStatus.ONGOING
        );

        long activeRides = acceptedRides + ongoingRides;

        Double earnings = rideRepository.calculateDriverEarnings(
                driverId,
                Ride.RideStatus.COMPLETED
        );

        String workStatus = !driver.isAvailable()
                ? "OFFLINE"
                : activeRides > 0 ? "BUSY" : "AVAILABLE";

        return ResponseEntity.ok(
                Map.of(
                        "driverId", driver.getId(),
                        "driverName", driver.getName(),
                        "availability", driver.isAvailable()
                                ? "ONLINE"
                                : "OFFLINE",
                        "workStatus", workStatus,
                        "totalRides", totalRides,
                        "completedRides", completedRides,
                        "activeRides", activeRides,
                        "totalEarnings", earnings != null ? earnings : 0.0,
                        "currency", "INR"
                )
        );
    }
}
