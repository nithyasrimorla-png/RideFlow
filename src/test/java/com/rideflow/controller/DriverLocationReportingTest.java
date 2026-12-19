package com.rideflow.controller;

import com.rideflow.entity.DriverLocation;
import com.rideflow.entity.Ride;
import com.rideflow.entity.User;
import com.rideflow.repository.DriverLocationRepository;
import com.rideflow.repository.RideRepository;
import com.rideflow.repository.UserRepository;
import com.rideflow.service.DriverAssignmentService;
import com.rideflow.service.DriverLocationService;
import com.rideflow.service.FareService;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DriverLocationReportingTest {

    private static Jwt jwtFor(Long userId, String role) {
        return new Jwt(
                "token-" + userId,
                Instant.now(),
                Instant.now().plusSeconds(3600),
                Map.of("alg", "HS256"),
                Map.of("sub", String.valueOf(userId), "role", role)
        );
    }

    private static User makeDriver(Long id, String name, boolean available) {
        User u = new User();
        u.setId(id);
        u.setName(name);
        u.setEmail(name.toLowerCase() + "@test.com");
        u.setPassword("secret");
        u.setRole(User.Role.DRIVER);
        u.setAvailable(available);
        return u;
    }

    private static User makeRider(Long id, String name) {
        User u = new User();
        u.setId(id);
        u.setName(name);
        u.setEmail(name.toLowerCase() + "@test.com");
        u.setPassword("secret");
        u.setRole(User.Role.RIDER);
        u.setAvailable(false);
        return u;
    }

    private static Ride makeRide(
            Long id,
            User rider,
            User driver,
            Ride.RideStatus status,
            Double lat,
            Double lon) {
        Ride r = new Ride();
        ReflectionTestUtils.setField(r, "id", id);
        r.setRider(rider);
        r.setDriver(driver);
        r.setPickupLocation("Pickup");
        r.setDropLocation("Drop");
        r.setFare(120.0);
        r.setStatus(status);
        r.setPickupLatitude(lat);
        r.setPickupLongitude(lon);
        return r;
    }

    @Test
    void idleOnlineDriver_sharesGps_andReceivesNearestRideAssignment() {
        UserRepository userRepo = mock(UserRepository.class);
        RideRepository rideRepo = mock(RideRepository.class);
        DriverLocationRepository locRepo = mock(DriverLocationRepository.class);

        User rider = makeRider(1L, "Rider1");
        User nearIdleDriver = makeDriver(10L, "NearIdle", true);
        User farIdleDriver = makeDriver(20L, "FarIdle", true);

        Map<Long, DriverLocation> storedLocations = new ConcurrentHashMap<>();
        AtomicLong locIdSeq = new AtomicLong(1);

        when(userRepo.findById(10L)).thenReturn(Optional.of(nearIdleDriver));
        when(userRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(nearIdleDriver));
        when(userRepo.findById(20L)).thenReturn(Optional.of(farIdleDriver));
        when(userRepo.findByIdForUpdate(20L)).thenReturn(Optional.of(farIdleDriver));
        when(userRepo.findById(1L)).thenReturn(Optional.of(rider));
        when(userRepo.findByRoleAndAvailableOrderByIdAsc(User.Role.DRIVER, true))
                .thenReturn(List.of(nearIdleDriver, farIdleDriver));

        when(locRepo.findByDriverId(anyLong())).thenAnswer(inv ->
                Optional.ofNullable(storedLocations.get((Long) inv.getArgument(0))));
        when(locRepo.findByDriverIdIn(anyCollection())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Collection<Long> ids = (Collection<Long>) inv.getArgument(0);
            return ids.stream().map(storedLocations::get).filter(Objects::nonNull).toList();
        });
        when(locRepo.save(any(DriverLocation.class))).thenAnswer(inv -> {
            DriverLocation dl = inv.getArgument(0);
            if (dl.getId() == null) {
                ReflectionTestUtils.setField(dl, "id", locIdSeq.getAndIncrement());
            }
            storedLocations.put(dl.getDriver().getId(), dl);
            return dl;
        });

        Map<Long, Ride> storedRides = new ConcurrentHashMap<>();
        AtomicLong rideIdSeq = new AtomicLong(500);
        when(rideRepo.existsByDriverIdAndStatusIn(anyLong(), anyList())).thenReturn(false);
        when(rideRepo.findBusyDriverIds(anyCollection(), anyList())).thenReturn(List.of());
        when(rideRepo.findEligiblePendingRides(eq(Ride.RideStatus.REQUESTED), any(LocalDateTime.class)))
                .thenReturn(List.of());
        when(rideRepo.findByIdForUpdate(anyLong())).thenAnswer(inv ->
                Optional.ofNullable(storedRides.get((Long) inv.getArgument(0))));
        when(rideRepo.findById(anyLong())).thenAnswer(inv ->
                Optional.ofNullable(storedRides.get((Long) inv.getArgument(0))));
        when(rideRepo.save(any(Ride.class))).thenAnswer(inv -> {
            Ride r = inv.getArgument(0);
            if (r.getId() == null) {
                ReflectionTestUtils.setField(r, "id", rideIdSeq.getAndIncrement());
            }
            storedRides.put(r.getId(), r);
            return r;
        });

        DriverLocationService locationService = new DriverLocationService(userRepo, locRepo);
        DriverAssignmentService assignmentService = new DriverAssignmentService(userRepo, rideRepo, locRepo);
        DriverController driverController = new DriverController(
                userRepo, rideRepo, assignmentService, locationService, null);
        RideController rideController = new RideController(
                rideRepo, userRepo, new FareService(), assignmentService);

        // Both idle online drivers publish GPS with no active ride
        ResponseEntity<?> locResp1 = driverController.updateDriverLocation(
                10L, Map.of("latitude", 12.9718, "longitude", 77.5948), jwtFor(10L, "DRIVER"));
        ResponseEntity<?> locResp2 = driverController.updateDriverLocation(
                20L, Map.of("latitude", 13.0800, "longitude", 77.7000), jwtFor(20L, "DRIVER"));

        assertEquals(HttpStatus.OK, locResp1.getStatusCode());
        assertEquals(HttpStatus.OK, locResp2.getStatusCode());
        assertEquals(2, storedLocations.size());

        // Rider books a coordinate-based ride -> nearest idle driver (10L) is assigned
        ResponseEntity<?> bookResp = rideController.bookRide(jwtFor(1L, "RIDER"), Map.of(
                "riderId", 1L,
                "pickupLocation", "MG Road",
                "dropLocation", "Koramangala",
                "distanceKm", 6.0,
                "pickupLatitude", 12.9716,
                "pickupLongitude", 77.5946
        ));

        assertEquals(HttpStatus.CREATED, bookResp.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) bookResp.getBody();
        assertNotNull(body);
        assertEquals("NearIdle", body.get("driverName"));
        assertEquals("ACCEPTED", body.get("status"));
    }

    @Test
    void stationaryDriver_identicalCoordinates_refreshesUpdatedAtWithoutDuplicateRow() {
        UserRepository userRepo = mock(UserRepository.class);
        DriverLocationRepository locRepo = mock(DriverLocationRepository.class);
        RideRepository rideRepo = mock(RideRepository.class);
        DriverAssignmentService assignmentService = mock(DriverAssignmentService.class);

        User driver = makeDriver(10L, "Stationary", true);
        DriverLocation existing = new DriverLocation();
        ReflectionTestUtils.setField(existing, "id", 77L);
        existing.setDriver(driver);
        existing.setLatitude(12.9716);
        existing.setLongitude(77.5946);
        LocalDateTime staleTime = LocalDateTime.now().minusSeconds(110);
        existing.setUpdatedAt(staleTime);

        when(userRepo.findById(10L)).thenReturn(Optional.of(driver));
        when(userRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(driver));
        when(locRepo.findByDriverId(10L)).thenReturn(Optional.of(existing));
        when(locRepo.save(any(DriverLocation.class))).thenAnswer(inv -> inv.getArgument(0));
        when(rideRepo.existsByDriverIdAndStatusIn(eq(10L), anyList())).thenReturn(false);

        DriverLocationService locationService = new DriverLocationService(userRepo, locRepo);
        DriverController driverController = new DriverController(
                userRepo, rideRepo, assignmentService, locationService, null);

        ResponseEntity<?> resp = driverController.updateDriverLocation(
                10L, Map.of("latitude", 12.9716, "longitude", 77.5946), jwtFor(10L, "DRIVER"));

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertEquals(77L, existing.getId());
        assertTrue(existing.getUpdatedAt().isAfter(staleTime),
                "updatedAt must refresh even when coordinates are unchanged");
    }

    @Test
    void driverLocationEndpoint_enforcesDriverRoleOwnershipAvailabilityAndCoordValidation() {
        UserRepository userRepo = mock(UserRepository.class);
        DriverLocationRepository locRepo = mock(DriverLocationRepository.class);
        RideRepository rideRepo = mock(RideRepository.class);
        DriverAssignmentService assignmentService = mock(DriverAssignmentService.class);

        User offlineDriver = makeDriver(10L, "Offline", false);
        when(userRepo.findById(10L)).thenReturn(Optional.of(offlineDriver));

        DriverLocationService locationService = new DriverLocationService(userRepo, locRepo);
        DriverController controller = new DriverController(
                userRepo, rideRepo, assignmentService, locationService, null);

        // Non-driver role rejected
        ResponseEntity<?> riderResp = controller.updateDriverLocation(
                10L, Map.of("latitude", 12.97, "longitude", 77.59), jwtFor(10L, "RIDER"));
        assertEquals(HttpStatus.FORBIDDEN, riderResp.getStatusCode());

        // Driver updating another driver's location rejected
        ResponseEntity<?> otherDriverResp = controller.updateDriverLocation(
                10L, Map.of("latitude", 12.97, "longitude", 77.59), jwtFor(99L, "DRIVER"));
        assertEquals(HttpStatus.FORBIDDEN, otherDriverResp.getStatusCode());

        // Out-of-range coordinates rejected
        ResponseEntity<?> badCoordResp = controller.updateDriverLocation(
                10L, Map.of("latitude", 95.0, "longitude", 77.59), jwtFor(10L, "DRIVER"));
        assertEquals(HttpStatus.BAD_REQUEST, badCoordResp.getStatusCode());

        // Offline driver rejected
        ResponseEntity<?> offlineResp = controller.updateDriverLocation(
                10L, Map.of("latitude", 12.97, "longitude", 77.59), jwtFor(10L, "DRIVER"));
        assertEquals(HttpStatus.CONFLICT, offlineResp.getStatusCode());
    }

    @Test
    void idleDriverLocationUpdate_dispatchesWaitingCoordinateRide() {
        UserRepository userRepo = mock(UserRepository.class);
        DriverLocationRepository locRepo = mock(DriverLocationRepository.class);
        RideRepository rideRepo = mock(RideRepository.class);
        DriverAssignmentService assignmentService = mock(DriverAssignmentService.class);

        User driver = makeDriver(10L, "Driver10", true);
        User rider = makeRider(1L, "Rider1");
        Ride dispatched = makeRide(300L, rider, driver, Ride.RideStatus.ACCEPTED, 12.97, 77.59);

        when(userRepo.findById(10L)).thenReturn(Optional.of(driver));
        when(userRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(driver));
        when(locRepo.findByDriverId(10L)).thenReturn(Optional.empty());
        when(locRepo.save(any(DriverLocation.class))).thenAnswer(inv -> inv.getArgument(0));
        when(rideRepo.existsByDriverIdAndStatusIn(eq(10L), anyList())).thenReturn(false);
        when(assignmentService.assignOldestPendingRide(10L)).thenReturn(dispatched);

        DriverLocationService locationService = new DriverLocationService(userRepo, locRepo);
        DriverController controller = new DriverController(
                userRepo, rideRepo, assignmentService, locationService, null);

        ResponseEntity<?> resp = controller.updateDriverLocation(
                10L, Map.of("latitude", 12.9716, "longitude", 77.5946), jwtFor(10L, "DRIVER"));

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) resp.getBody();
        assertNotNull(body);
        assertEquals(300L, body.get("assignedRideId"));
        assertEquals("ACCEPTED", body.get("assignedRideStatus"));
    }

    @Test
    void activeRideTrackingEndpoint_preservedAndRefreshesUpdatedAt() {
        UserRepository userRepo = mock(UserRepository.class);
        DriverLocationRepository locRepo = mock(DriverLocationRepository.class);
        RideRepository rideRepo = mock(RideRepository.class);

        User rider = makeRider(1L, "Rider1");
        User driver = makeDriver(10L, "Driver10", true);
        Ride ongoing = makeRide(200L, rider, driver, Ride.RideStatus.ONGOING, 12.97, 77.59);

        DriverLocation existing = new DriverLocation();
        ReflectionTestUtils.setField(existing, "id", 88L);
        existing.setDriver(driver);
        existing.setLatitude(12.9716);
        existing.setLongitude(77.5946);
        LocalDateTime oldTime = LocalDateTime.now().minusSeconds(100);
        existing.setUpdatedAt(oldTime);

        when(userRepo.findById(10L)).thenReturn(Optional.of(driver));
        when(userRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(driver));
        when(rideRepo.findById(200L)).thenReturn(Optional.of(ongoing));
        when(locRepo.findByDriverId(10L)).thenReturn(Optional.of(existing));
        when(locRepo.save(any(DriverLocation.class))).thenAnswer(inv -> inv.getArgument(0));

        DriverLocationService locationService = new DriverLocationService(userRepo, locRepo);
        LiveTrackingController trackingController = new LiveTrackingController(
                locRepo, rideRepo, userRepo, locationService);

        ResponseEntity<?> resp = trackingController.updateDriverLocation(
                200L, 10L, Map.of("latitude", 12.9716, "longitude", 77.5946), jwtFor(10L, "DRIVER"));

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) resp.getBody();
        assertNotNull(body);
        assertEquals(200L, body.get("rideId"));
        assertEquals(10L, body.get("driverId"));
        assertTrue(existing.getUpdatedAt().isAfter(oldTime));

        // Completed ride still rejects active-ride tracking updates
        ongoing.setStatus(Ride.RideStatus.COMPLETED);
        ResponseEntity<?> completedResp = trackingController.updateDriverLocation(
                200L, 10L, Map.of("latitude", 12.9716, "longitude", 77.5946), jwtFor(10L, "DRIVER"));
        assertEquals(HttpStatus.CONFLICT, completedResp.getStatusCode());
    }
}
