
package com.rideflow.controller;

import com.rideflow.entity.Ride;
import com.rideflow.entity.User;
import com.rideflow.repository.RideRepository;
import com.rideflow.repository.UserRepository;
import com.rideflow.service.DriverAssignmentService;
import com.rideflow.service.FareService;
import com.rideflow.service.NotificationService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

@RestController
@RequestMapping("/api/rides")
@CrossOrigin(origins = "http://localhost:5173")
public class RideController {

    private static final List<Ride.RideStatus> ACTIVE_STATUSES =
            List.of(
                    Ride.RideStatus.ACCEPTED,
                    Ride.RideStatus.ONGOING
            );

    private final RideRepository rideRepository;
    private final UserRepository userRepository;
    private final FareService fareService;
    private final DriverAssignmentService driverAssignmentService;
    private final TransactionTemplate transactionTemplate;
    private final NotificationService notificationService;

    @Autowired
    public RideController(
            RideRepository rideRepository,
            UserRepository userRepository,
            FareService fareService,
            DriverAssignmentService driverAssignmentService,
            TransactionTemplate transactionTemplate,
            NotificationService notificationService) {

        this.rideRepository = rideRepository;
        this.userRepository = userRepository;
        this.fareService = fareService;
        this.driverAssignmentService = driverAssignmentService;
        this.transactionTemplate = transactionTemplate;
        this.notificationService = notificationService;
    }

    public RideController(
            RideRepository rideRepository,
            UserRepository userRepository,
            FareService fareService,
            DriverAssignmentService driverAssignmentService,
            TransactionTemplate transactionTemplate) {

        this(rideRepository, userRepository, fareService, driverAssignmentService, transactionTemplate, null);
    }

    public RideController(
            RideRepository rideRepository,
            UserRepository userRepository,
            FareService fareService,
            DriverAssignmentService driverAssignmentService) {

        this(rideRepository, userRepository, fareService, driverAssignmentService, null, null);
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
        } catch (NumberFormatException | NullPointerException e) {
            return null;
        }
    }


    private String getAuthenticatedRole(Jwt jwt) {
        return jwt != null ? jwt.getClaimAsString("role") : null;
    }


    @PostMapping("/book")
    public ResponseEntity<?> bookRide(
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody Map<String, Object> request) {

        Long authenticatedUserId = getAuthenticatedUserId(jwt);

        if (authenticatedUserId == null
                || !"RIDER".equals(getAuthenticatedRole(jwt))) {

            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Only riders can book rides"));
        }

        if (request.get("riderId") == null
                || request.get("pickupLocation") == null
                || request.get("dropLocation") == null
                || request.get("distanceKm") == null) {

            return ResponseEntity.badRequest()
                    .body(Map.of(
                            "message",
                            "Rider ID, pickup, drop and distance are required"
                    ));
        }

        try {
            Long riderId = Long.parseLong(
                    request.get("riderId").toString()
            );

            if (!authenticatedUserId.equals(riderId)) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN)
                        .body(Map.of(
                                "message",
                                "You can only book rides for your own account"
                        ));
            }

            String pickupLocation =
                    request.get("pickupLocation").toString().trim();

            String dropLocation =
                    request.get("dropLocation").toString().trim();

            double distanceKm = Double.parseDouble(
                    request.get("distanceKm").toString()
            );

            if (!Double.isFinite(distanceKm) || distanceKm <= 0) {
                return ResponseEntity.badRequest()
                        .body(Map.of(
                                "message",
                                "Distance must be a valid positive number"
                        ));
            }

            if (pickupLocation.isBlank()
                    || dropLocation.isBlank()) {

                return ResponseEntity.badRequest()
                        .body(Map.of(
                                "message",
                                "Pickup and drop locations cannot be empty"
                        ));
            }

            User rider = userRepository.findById(authenticatedUserId)
                    .orElse(null);

            if (rider == null
                    || rider.getRole() != User.Role.RIDER) {

                return ResponseEntity.status(HttpStatus.FORBIDDEN)
                        .body(Map.of(
                                "message",
                                "Valid rider account not found"
                        ));
            }

            double durationMinutes = 0.0;
            if (request.get("durationMinutes") != null) {
                try {
                    durationMinutes = Double.parseDouble(
                            request.get("durationMinutes").toString()
                    );
                } catch (NumberFormatException e) {
                    return ResponseEntity.badRequest()
                            .body(Map.of(
                                    "message",
                                    "Duration must be a valid number"
                            ));
                }
                if (!Double.isFinite(durationMinutes) || durationMinutes < 0) {
                    return ResponseEntity.badRequest()
                            .body(Map.of(
                                    "message",
                                    "Duration must be zero or greater"
                            ));
                }
            }

            FareService.VehicleType vehicleType = request.get("vehicleType") != null
                    ? FareService.VehicleType.fromValue(request.get("vehicleType").toString())
                    : FareService.VehicleType.STANDARD;

            FareService.FareBreakdown fareBreakdown =
                    fareService.calculateFareBreakdown(distanceKm, durationMinutes, vehicleType);
            Map<String, Object> fareDetails = fareBreakdown.toMap();
            Double calculatedFare = fareBreakdown.totalFare();

            Double pickupLatitude = null;
            Double pickupLongitude = null;

            if (request.get("pickupLatitude") != null || request.get("pickupLongitude") != null) {
                if (request.get("pickupLatitude") == null || request.get("pickupLongitude") == null) {
                    return ResponseEntity.badRequest()
                            .body(Map.of("message", "Both pickup latitude and longitude must be provided"));
                }

                try {
                    double lat = Double.parseDouble(request.get("pickupLatitude").toString());
                    double lon = Double.parseDouble(request.get("pickupLongitude").toString());

                    if (!Double.isFinite(lat) || lat < -90.0 || lat > 90.0
                            || !Double.isFinite(lon) || lon < -180.0 || lon > 180.0) {
                        return ResponseEntity.badRequest()
                                .body(Map.of("message", "Pickup latitude must be between -90 and 90, and longitude between -180 and 180"));
                    }

                    pickupLatitude = lat;
                    pickupLongitude = lon;
                } catch (NumberFormatException e) {
                    return ResponseEntity.badRequest()
                            .body(Map.of("message", "Pickup coordinates must be valid numbers"));
                }
            }

            String bookingTypeRaw = request.get("bookingType") != null
                    ? request.get("bookingType").toString().trim().toUpperCase()
                    : null;

            if (bookingTypeRaw != null
                    && !"NOW".equals(bookingTypeRaw)
                    && !"SCHEDULED".equals(bookingTypeRaw)) {
                return ResponseEntity.badRequest()
                        .body(Map.of("message", "Invalid booking type. Use NOW or SCHEDULED"));
            }

            Object scheduledFlagRaw = request.get("scheduled");
            Boolean scheduledFlag = null;
            if (scheduledFlagRaw != null) {
                if (scheduledFlagRaw instanceof Boolean b) {
                    scheduledFlag = b;
                } else {
                    String s = scheduledFlagRaw.toString().trim();
                    if ("true".equalsIgnoreCase(s)) {
                        scheduledFlag = Boolean.TRUE;
                    } else if ("false".equalsIgnoreCase(s)) {
                        scheduledFlag = Boolean.FALSE;
                    } else {
                        return ResponseEntity.badRequest()
                                .body(Map.of("message", "Invalid scheduled flag"));
                    }
                }
            }

            if ("NOW".equals(bookingTypeRaw) && Boolean.TRUE.equals(scheduledFlag)) {
                return ResponseEntity.badRequest()
                        .body(Map.of("message", "Conflicting booking type and scheduled flag"));
            }

            if ("SCHEDULED".equals(bookingTypeRaw) && Boolean.FALSE.equals(scheduledFlag)) {
                return ResponseEntity.badRequest()
                        .body(Map.of("message", "Conflicting booking type and scheduled flag"));
            }

            boolean isScheduled =
                    "SCHEDULED".equals(bookingTypeRaw) || Boolean.TRUE.equals(scheduledFlag);

            Object scheduledTimeRaw = request.get("scheduledTime");
            String scheduledTimeText = scheduledTimeRaw != null
                    ? scheduledTimeRaw.toString().trim()
                    : null;
            if (scheduledTimeText != null && scheduledTimeText.isEmpty()) {
                scheduledTimeText = null;
            }

            if (!isScheduled && scheduledTimeText != null) {
                return ResponseEntity.badRequest()
                        .body(Map.of("message", "Scheduled pickup time is only allowed for scheduled rides"));
            }

            LocalDateTime scheduledTime = null;
            if (isScheduled) {
                if (scheduledTimeText == null) {
                    return ResponseEntity.badRequest()
                            .body(Map.of("message", "Scheduled pickup date and time are required"));
                }

                try {
                    scheduledTime = LocalDateTime.parse(scheduledTimeText);
                } catch (DateTimeParseException e) {
                    return ResponseEntity.badRequest()
                            .body(Map.of("message", "Invalid scheduled pickup date and time format"));
                }

                if (!scheduledTime.isAfter(LocalDateTime.now())) {
                    return ResponseEntity.badRequest()
                            .body(Map.of("message", "Scheduled pickup time must be in the future"));
                }
            }

            Ride ride = new Ride();
            ride.setRider(rider);
            ride.setPickupLocation(pickupLocation);
            ride.setDropLocation(dropLocation);
            ride.setFare(calculatedFare);
            ride.setVehicleType(vehicleType);
            ride.setDistanceKm(fareBreakdown.distanceKm());
            ride.setDurationMinutes(fareBreakdown.durationMinutes());
            ride.setBaseFare(fareBreakdown.baseFare());
            ride.setDistanceFare(fareBreakdown.distanceFare());
            ride.setTimeFare(fareBreakdown.timeFare());
            ride.setMinimumFareAdjustment(fareBreakdown.minimumFareAdjustment());
            ride.setEstimatedFare(calculatedFare);
            ride.setFareFinalized(false);
            ride.setPickupLatitude(pickupLatitude);
            ride.setPickupLongitude(pickupLongitude);
            ride.setScheduled(isScheduled);
            ride.setScheduledTime(scheduledTime);

            Ride savedRide = rideRepository.save(ride);

            if (notificationService != null) {
                notificationService.notifyRideBooked(savedRide);
            }

            // Scheduled rides must wait until their scheduled pickup time before assignment.
            User assignedDriver = savedRide.isScheduled()
                    ? null
                    : driverAssignmentService.assignDriver(savedRide);

            Map<String, Object> response = new HashMap<>();

            response.put(
                    "message",
                    savedRide.isScheduled()
                            ? "Ride scheduled successfully"
                            : "Ride booked successfully"
            );
            response.put("rideId", savedRide.getId());
            response.put("riderName", rider.getName());
            response.put("scheduled", savedRide.isScheduled());
            if (savedRide.getScheduledTime() != null) {
                response.put("scheduledTime", savedRide.getScheduledTime().toString());
            }

            response.put(
                    "driverName",
                    assignedDriver != null
                            ? assignedDriver.getName()
                            : "Not assigned"
            );

            response.put(
                    "assignmentMessage",
                    savedRide.isScheduled()
                            ? "Driver will be assigned at your scheduled pickup time."
                            : assignedDriver != null
                                    ? "Driver assigned successfully"
                                    : "No online driver available. Waiting for a driver."
            );

            response.put("pickupLocation", savedRide.getPickupLocation());
            response.put("dropLocation", savedRide.getDropLocation());
            if (savedRide.getPickupLatitude() != null) {
                response.put("pickupLatitude", savedRide.getPickupLatitude());
                response.put("pickupLongitude", savedRide.getPickupLongitude());
            }
            response.put("distanceKm", savedRide.getDistanceKm() != null ? savedRide.getDistanceKm() : distanceKm);
            response.put("durationMinutes", savedRide.getDurationMinutes() != null ? savedRide.getDurationMinutes() : durationMinutes);
            response.put("vehicleType", vehicleType.name());
            response.put("vehicleLabel", vehicleType.getDisplayName());
            response.put("fare", savedRide.getFare());
            response.put("estimatedFare", savedRide.getEstimatedFare());
            response.put("fareFinalized", savedRide.isFareFinalized());
            response.put("fareBreakdown", fareDetails);
            response.put("status", savedRide.getStatus().toString());

            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(response);

        } catch (NumberFormatException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of(
                            "message",
                            "Invalid rider ID or distance"
                    ));

        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", e.getMessage()));
        }
    }


    @GetMapping("/rider/{riderId}")
    public ResponseEntity<?> getRiderHistory(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long riderId) {

        Long authenticatedUserId = getAuthenticatedUserId(jwt);

        if (!"RIDER".equals(getAuthenticatedRole(jwt))
                || authenticatedUserId == null
                || !authenticatedUserId.equals(riderId)) {

            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of(
                            "message",
                            "You can only access your own ride history"
                    ));
        }

        User rider = userRepository.findById(authenticatedUserId)
                .orElse(null);

        if (rider == null
                || rider.getRole() != User.Role.RIDER) {

            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Rider not found"));
        }

        List<Map<String, Object>> history =
                rideRepository.findByRiderId(authenticatedUserId)
                        .stream()
                        .<Map<String, Object>>map(this::convertRideToResponse)
                        .toList();

        return ResponseEntity.ok(history);
    }


    @GetMapping("/driver/{driverId}")
    public ResponseEntity<?> getDriverHistory(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long driverId) {

        Long authenticatedUserId = getAuthenticatedUserId(jwt);

        if (!"DRIVER".equals(getAuthenticatedRole(jwt))
                || authenticatedUserId == null
                || !authenticatedUserId.equals(driverId)) {

            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of(
                            "message",
                            "You can only access your own driver history"
                    ));
        }

        User driver = userRepository.findById(authenticatedUserId)
                .orElse(null);

        if (driver == null
                || driver.getRole() != User.Role.DRIVER) {

            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Driver not found"));
        }

        List<Map<String, Object>> history =
                rideRepository.findByDriverId(authenticatedUserId)
                        .stream()
                        .<Map<String, Object>>map(this::convertRideToResponse)
                        .toList();

        return ResponseEntity.ok(history);
    }


    @GetMapping("/available/{driverId}")
    public ResponseEntity<?> getAvailableRides(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long driverId) {

        Long authenticatedUserId = getAuthenticatedUserId(jwt);

        if (!"DRIVER".equals(getAuthenticatedRole(jwt))
                || authenticatedUserId == null
                || !authenticatedUserId.equals(driverId)) {

            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of(
                            "message",
                            "Only drivers can access their available rides"
                    ));
        }

        User driver = userRepository.findById(authenticatedUserId)
                .orElse(null);

        if (driver == null
                || driver.getRole() != User.Role.DRIVER) {

            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Driver not found"));
        }

        boolean busy = rideRepository.existsByDriverIdAndStatusIn(
                authenticatedUserId,
                ACTIVE_STATUSES
        );

        if (!driver.isAvailable() || busy) {
            return ResponseEntity.ok(List.of());
        }

        List<Map<String, Object>> availableRides =
                rideRepository.findEligiblePendingRides(
                                Ride.RideStatus.REQUESTED,
                                LocalDateTime.now()
                        )
                        .stream()
                        .<Map<String, Object>>map(this::convertRideToResponse)
                        .toList();

        return ResponseEntity.ok(availableRides);
    }

    @GetMapping("/scheduled/{driverId}")
    public ResponseEntity<?> getScheduledRides(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long driverId) {

        Long authenticatedUserId = getAuthenticatedUserId(jwt);

        if (!"DRIVER".equals(getAuthenticatedRole(jwt))
                || authenticatedUserId == null
                || !authenticatedUserId.equals(driverId)) {

            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of(
                            "message",
                            "Only drivers can access upcoming scheduled rides"
                    ));
        }

        User driver = userRepository.findById(authenticatedUserId)
                .orElse(null);

        if (driver == null
                || driver.getRole() != User.Role.DRIVER) {

            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Driver not found"));
        }

        List<Map<String, Object>> scheduledRides =
                rideRepository.findUpcomingScheduledRides(
                                Ride.RideStatus.REQUESTED,
                                LocalDateTime.now()
                        )
                        .stream()
                        .<Map<String, Object>>map(this::convertRideToResponse)
                        .toList();

        return ResponseEntity.ok(scheduledRides);
    }


    private record AcceptRideResult(ResponseEntity<?> errorResponse, Ride ride, User driver) {}

    @PutMapping("/{rideId}/accept/{driverId}")
    public ResponseEntity<?> acceptRide(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long rideId,
            @PathVariable Long driverId) {

        Long authenticatedUserId = getAuthenticatedUserId(jwt);

        if (!"DRIVER".equals(getAuthenticatedRole(jwt))
                || authenticatedUserId == null
                || !authenticatedUserId.equals(driverId)) {

            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of(
                            "message",
                            "You can only accept rides using your own driver account"
                    ));
        }

        // Lock order: rides(rideId) -> users(driverId), matching DriverAssignmentService.
        AcceptRideResult acceptResult = executeInTransaction(() -> {
            Ride ride = rideRepository.findByIdForUpdate(rideId)
                    .orElse(null);

            if (ride == null) {
                return new AcceptRideResult(
                        ResponseEntity.status(HttpStatus.NOT_FOUND)
                                .body(Map.of("message", "Ride not found")),
                        null,
                        null
                );
            }

            if (ride.getStatus() != Ride.RideStatus.REQUESTED
                    || ride.getDriver() != null) {
                return new AcceptRideResult(
                        ResponseEntity.status(HttpStatus.CONFLICT)
                                .body(Map.of(
                                        "message",
                                        "Ride is no longer available or your availability changed"
                                )),
                        null,
                        null
                );
            }

            LocalDateTime now = LocalDateTime.now();
            if (!ride.isEligibleForDispatch(now)) {
                return new AcceptRideResult(
                        ResponseEntity.status(HttpStatus.CONFLICT)
                                .body(Map.of(
                                        "message",
                                        "Scheduled rides cannot be accepted before their scheduled pickup time"
                                )),
                        null,
                        null
                );
            }

            User driver = userRepository.findByIdForUpdate(
                    authenticatedUserId
            ).orElse(null);

            if (driver == null
                    || driver.getRole() != User.Role.DRIVER) {
                return new AcceptRideResult(
                        ResponseEntity.status(HttpStatus.NOT_FOUND)
                                .body(Map.of("message", "Driver not found")),
                        null,
                        null
                );
            }

            if (!driver.isAvailable()) {
                return new AcceptRideResult(
                        ResponseEntity.status(HttpStatus.CONFLICT)
                                .body(Map.of(
                                        "message",
                                        "You are offline. Go online to accept rides."
                                )),
                        null,
                        null
                );
            }

            boolean alreadyBusy =
                    rideRepository.existsByDriverIdAndStatusIn(
                            authenticatedUserId,
                            ACTIVE_STATUSES
                    );

            if (alreadyBusy) {
                return new AcceptRideResult(
                        ResponseEntity.status(HttpStatus.CONFLICT)
                                .body(Map.of(
                                        "message",
                                        "You already have an active ride. Complete or cancel it before accepting another ride.",
                                        "workStatus",
                                        "BUSY"
                                )),
                        null,
                        null
                );
            }

            int updatedRows = rideRepository.assignDriverIfAvailable(
                    rideId,
                    driver,
                    authenticatedUserId,
                    Ride.RideStatus.REQUESTED,
                    Ride.RideStatus.ACCEPTED,
                    now
            );

            if (updatedRows == 0) {
                return new AcceptRideResult(
                        ResponseEntity.status(HttpStatus.CONFLICT)
                                .body(Map.of(
                                        "message",
                                        "Ride is no longer available or your availability changed"
                                )),
                        null,
                        null
                );
            }

            return new AcceptRideResult(null, ride, driver);
        });

        if (acceptResult.errorResponse() != null) {
            return acceptResult.errorResponse();
        }

        Ride acceptedRide = acceptResult.ride();
        User driver = acceptResult.driver();

        if (notificationService != null) {
            if (acceptedRide.isScheduled()) {
                notificationService.notifyScheduledRideEligibleForRider(acceptedRide);
                notificationService.notifyScheduledRideEligibleForDriver(acceptedRide, driver.getId());
            }
            notificationService.notifyRideAccepted(acceptedRide, driver);
        }

        return ResponseEntity.ok(Map.of(
                "message", "Ride accepted successfully",
                "rideId", rideId,
                "driverName", driver.getName(),
                "status", Ride.RideStatus.ACCEPTED.toString(),
                "workStatus", "BUSY"
        ));
    }

    private record StatusUpdateResult(ResponseEntity<?> errorResponse, Ride updatedRide, User driver) {}

    @PutMapping("/{rideId}/status/{driverId}")
    public ResponseEntity<?> updateRideStatus(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long rideId,
            @PathVariable Long driverId,
            @RequestBody Map<String, String> request) {

        Long authenticatedUserId = getAuthenticatedUserId(jwt);

        if (!"DRIVER".equals(getAuthenticatedRole(jwt))
                || authenticatedUserId == null
                || !authenticatedUserId.equals(driverId)) {

            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of(
                            "message",
                            "Only the authenticated driver can update ride status"
                    ));
        }

        String newStatus = request.get("status");

        if (newStatus == null || newStatus.isBlank()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", "Status is required"));
        }

        // Commit the status update in TX1 and release the ride lock before
        // dispatching a pending ride in TX2.
        StatusUpdateResult updateResult = executeInTransaction(() -> {
            Ride ride = rideRepository.findByIdForUpdate(rideId)
                    .orElse(null);

            if (ride == null) {
                return new StatusUpdateResult(
                        ResponseEntity.status(HttpStatus.NOT_FOUND)
                                .body(Map.of("message", "Ride not found")),
                        null,
                        null
                );
            }

            User driver = userRepository.findById(authenticatedUserId)
                    .orElse(null);

            if (driver == null
                    || driver.getRole() != User.Role.DRIVER) {
                return new StatusUpdateResult(
                        ResponseEntity.status(HttpStatus.NOT_FOUND)
                                .body(Map.of("message", "Driver not found")),
                        null,
                        null
                );
            }

            if (ride.getDriver() == null
                    || !ride.getDriver().getId().equals(authenticatedUserId)) {
                return new StatusUpdateResult(
                        ResponseEntity.status(HttpStatus.FORBIDDEN)
                                .body(Map.of(
                                        "message",
                                        "You are not authorized to update this ride"
                                )),
                        null,
                        null
                );
            }

            Ride.RideStatus currentStatus = ride.getStatus();

            if ("ONGOING".equalsIgnoreCase(newStatus)
                    && currentStatus == Ride.RideStatus.ACCEPTED) {
                ride.setStatus(Ride.RideStatus.ONGOING);
            } else if ("COMPLETED".equalsIgnoreCase(newStatus)
                    && currentStatus == Ride.RideStatus.ONGOING) {
                ride.setStatus(Ride.RideStatus.COMPLETED);
                Double finalizedFare = ride.getEstimatedFare() != null
                        ? ride.getEstimatedFare()
                        : ride.getFare();
                if (finalizedFare != null) {
                    ride.setFinalFare(finalizedFare);
                    ride.setFare(finalizedFare);
                }
                ride.setFareFinalized(true);
            } else {
                return new StatusUpdateResult(
                        ResponseEntity.badRequest()
                                .body(Map.of(
                                        "message",
                                        "Invalid ride status transition"
                                )),
                        null,
                        null
                );
            }

            Ride savedRide = rideRepository.save(ride);
            return new StatusUpdateResult(null, savedRide, driver);
        });

        if (updateResult.errorResponse() != null) {
            return updateResult.errorResponse();
        }

        Ride updatedRide = updateResult.updatedRide();
        User driver = updateResult.driver();

        if (notificationService != null) {
            if (updatedRide.getStatus() == Ride.RideStatus.ONGOING) {
                notificationService.notifyRideStarted(updatedRide);
            } else if (updatedRide.getStatus() == Ride.RideStatus.COMPLETED) {
                notificationService.notifyRideCompleted(updatedRide);
            }
        }

        Ride nextRide = null;

        if (updatedRide.getStatus() == Ride.RideStatus.COMPLETED) {
            nextRide = driverAssignmentService
                    .assignOldestPendingRide(authenticatedUserId);
        }

        User latestDriver = userRepository.findById(authenticatedUserId)
                .orElse(driver);

        boolean stillBusy =
                rideRepository.existsByDriverIdAndStatusIn(
                        authenticatedUserId,
                        ACTIVE_STATUSES
                );

        String workStatus = !latestDriver.isAvailable()
                ? "OFFLINE"
                : stillBusy ? "BUSY" : "AVAILABLE";

        Map<String, Object> response = new HashMap<>();

        response.put("message", "Ride status updated successfully");
        response.put("rideId", updatedRide.getId());
        response.put("status", updatedRide.getStatus().toString());
        response.put("workStatus", workStatus);
        response.put("fare", updatedRide.getFare());
        response.put("estimatedFare", updatedRide.getEstimatedFare() != null ? updatedRide.getEstimatedFare() : updatedRide.getFare());
        if (updatedRide.getFinalFare() != null) {
            response.put("finalFare", updatedRide.getFinalFare());
        }
        response.put("fareFinalized", updatedRide.isFareFinalized());

        if (nextRide != null) {
            response.put("nextRideId", nextRide.getId());
            response.put("nextRideStatus", nextRide.getStatus().toString());
            response.put(
                    "message",
                    "Ride completed successfully. Next waiting ride assigned."
            );
        }

        return ResponseEntity.ok(response);
    }

    private record CancelRideResult(
            ResponseEntity<?> errorResponse,
            Ride cancelledRide,
            Long freedDriverId,
            boolean cancelledByRider) {}

    @PutMapping("/{rideId}/cancel/{userId}")
    public ResponseEntity<?> cancelRide(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long rideId,
            @PathVariable Long userId) {

        Long authenticatedUserId = getAuthenticatedUserId(jwt);
        String authenticatedRole = getAuthenticatedRole(jwt);

        if (authenticatedUserId == null
                || !authenticatedUserId.equals(userId)) {

            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of(
                            "message",
                            "You can only cancel rides using your own account"
                    ));
        }

        if (!"RIDER".equals(authenticatedRole)
                && !"DRIVER".equals(authenticatedRole)) {

            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Invalid user role"));
        }

        // Commit the cancellation in TX1 and release the ride lock before
        // dispatching a pending ride in TX2.
        CancelRideResult cancelResult = executeInTransaction(() -> {
            Ride ride = rideRepository.findByIdForUpdate(rideId)
                    .orElse(null);

            if (ride == null) {
                return new CancelRideResult(
                        ResponseEntity.status(HttpStatus.NOT_FOUND)
                                .body(Map.of("message", "Ride not found")),
                        null,
                        null,
                        false
                );
            }

            User user = userRepository.findById(authenticatedUserId)
                    .orElse(null);

            if (user == null) {
                return new CancelRideResult(
                        ResponseEntity.status(HttpStatus.NOT_FOUND)
                                .body(Map.of("message", "User not found")),
                        null,
                        null,
                        false
                );
            }

            boolean isRider =
                    user.getRole() == User.Role.RIDER
                    && ride.getRider().getId().equals(authenticatedUserId);

            boolean isDriver =
                    user.getRole() == User.Role.DRIVER
                    && ride.getDriver() != null
                    && ride.getDriver().getId().equals(authenticatedUserId);

            if (!isRider && !isDriver) {
                return new CancelRideResult(
                        ResponseEntity.status(HttpStatus.FORBIDDEN)
                                .body(Map.of(
                                        "message",
                                        "Not authorized to cancel this ride"
                                )),
                        null,
                        null,
                        false
                );
            }

            if (ride.getStatus() != Ride.RideStatus.REQUESTED
                    && ride.getStatus() != Ride.RideStatus.ACCEPTED) {
                return new CancelRideResult(
                        ResponseEntity.badRequest()
                                .body(Map.of(
                                        "message",
                                        "This ride cannot be cancelled"
                                )),
                        null,
                        null,
                        false
                );
            }

            Long freedDriverId = null;

            if (ride.getStatus() == Ride.RideStatus.ACCEPTED
                    && ride.getDriver() != null) {
                freedDriverId = ride.getDriver().getId();
            }

            ride.setStatus(Ride.RideStatus.CANCELLED);

            Ride savedRide = rideRepository.save(ride);
            return new CancelRideResult(null, savedRide, freedDriverId, isRider);
        });

        if (cancelResult.errorResponse() != null) {
            return cancelResult.errorResponse();
        }

        Ride cancelledRide = cancelResult.cancelledRide();
        Long freedDriverId = cancelResult.freedDriverId();

        if (notificationService != null) {
            notificationService.notifyRideCancelled(
                    cancelledRide,
                    cancelResult.cancelledByRider(),
                    freedDriverId
            );
        }

        Ride nextRide = null;

        if (freedDriverId != null) {
            nextRide = driverAssignmentService
                    .assignOldestPendingRide(freedDriverId);
        }

        Map<String, Object> response = new HashMap<>();

        response.put("message", "Ride cancelled successfully");
        response.put("rideId", cancelledRide.getId());
        response.put("status", cancelledRide.getStatus().toString());

        if (nextRide != null) {
            response.put("nextRideId", nextRide.getId());
            response.put("nextRideStatus", nextRide.getStatus().toString());
            response.put(
                    "assignmentMessage",
                    "The oldest waiting ride has been assigned to the available driver."
            );
        }

        return ResponseEntity.ok(response);
    }

    private Map<String, Object> buildPersistedFareBreakdown(
            Ride ride,
            FareService.VehicleType vehicleType,
            Double totalFare) {
        if (ride.getBaseFare() == null) {
            return null;
        }
        Map<String, Object> breakdown = new HashMap<>();
        breakdown.put("vehicleType", vehicleType.name());
        breakdown.put("vehicleLabel", vehicleType.getDisplayName());
        breakdown.put("distanceKm", ride.getDistanceKm());
        breakdown.put("durationMinutes", ride.getDurationMinutes() != null ? ride.getDurationMinutes() : 0.0);
        breakdown.put("baseFare", ride.getBaseFare());
        breakdown.put("ratePerKm", vehicleType.getRatePerKm());
        breakdown.put("distanceFare", ride.getDistanceFare() != null ? ride.getDistanceFare() : 0.0);
        breakdown.put("ratePerMinute", vehicleType.getRatePerMinute());
        breakdown.put("timeFare", ride.getTimeFare() != null ? ride.getTimeFare() : 0.0);
        breakdown.put("minimumFare", vehicleType.getMinimumFare());
        breakdown.put("minimumFareAdjustment", ride.getMinimumFareAdjustment() != null ? ride.getMinimumFareAdjustment() : 0.0);
        breakdown.put("totalFare", totalFare);
        breakdown.put("currency", FareService.CURRENCY);
        return breakdown;
    }

    private Map<String, Object> convertRideToResponse(Ride ride) {

        FareService.VehicleType effectiveVehicleType =
                ride.getVehicleType() != null
                        ? ride.getVehicleType()
                        : FareService.VehicleType.STANDARD;
        boolean fareFinalized = ride.isFareFinalized()
                || ride.getStatus() == Ride.RideStatus.COMPLETED;
        Double estimatedFare = ride.getEstimatedFare() != null
                ? ride.getEstimatedFare()
                : ride.getFare();
        Double finalFare = fareFinalized
                ? (ride.getFinalFare() != null ? ride.getFinalFare() : ride.getFare())
                : null;
        Double displayFare = finalFare != null ? finalFare : estimatedFare;

        Map<String, Object> response = new HashMap<>();
        response.put("rideId", ride.getId());
        response.put("riderName", ride.getRider().getName());
        response.put("driverName", ride.getDriver() != null
                ? ride.getDriver().getName()
                : "Not assigned");
        response.put("pickupLocation", ride.getPickupLocation());
        response.put("dropLocation", ride.getDropLocation());
        response.put("fare", displayFare);
        response.put("estimatedFare", estimatedFare);
        if (finalFare != null) {
            response.put("finalFare", finalFare);
        }
        response.put("fareFinalized", fareFinalized);
        response.put("vehicleType", effectiveVehicleType.name());
        response.put("vehicleLabel", effectiveVehicleType.getDisplayName());
        if (ride.getDistanceKm() != null) {
            response.put("distanceKm", ride.getDistanceKm());
        }
        if (ride.getDurationMinutes() != null) {
            response.put("durationMinutes", ride.getDurationMinutes());
        }
        Map<String, Object> fareBreakdown =
                buildPersistedFareBreakdown(ride, effectiveVehicleType, displayFare);
        if (fareBreakdown != null) {
            response.put("fareBreakdown", fareBreakdown);
        }
        response.put("status", ride.getStatus().toString());
        response.put("createdAt", ride.getCreatedAt().toString());
        response.put("scheduled", ride.isScheduled());

        if (ride.getScheduledTime() != null) {
            response.put("scheduledTime", ride.getScheduledTime().toString());
        }

        if (ride.getPickupLatitude() != null) {
            response.put("pickupLatitude", ride.getPickupLatitude());
            response.put("pickupLongitude", ride.getPickupLongitude());
        }

        return response;
    }
}
