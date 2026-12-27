package com.rideflow.service;

import com.rideflow.controller.FareController;
import com.rideflow.controller.RideController;
import com.rideflow.entity.Ride;
import com.rideflow.entity.User;
import com.rideflow.repository.RideRepository;
import com.rideflow.repository.UserRepository;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FareEstimationAndBreakdownTest {

    private static Jwt jwtFor(Long userId, String role) {
        return new Jwt(
                "token-" + userId,
                Instant.now(),
                Instant.now().plusSeconds(3600),
                Map.of("alg", "HS256"),
                Map.of("sub", String.valueOf(userId), "role", role)
        );
    }

    private static User makeUser(Long id, String name, User.Role role) {
        User u = new User();
        u.setId(id);
        u.setName(name);
        u.setEmail(name.toLowerCase() + "@test.com");
        u.setPassword("secret");
        u.setRole(role);
        u.setAvailable(role == User.Role.DRIVER);
        return u;
    }

    @Test
    void fareService_calculatesAllVehicleTypesAndMinimumFareAdjustments() {
        FareService service = new FareService();

        // STANDARD preserves existing formula: 40 + 12*km + 0*min, min 50
        FareService.FareBreakdown standard = service.calculateFareBreakdown(
                5.0, 15.0, FareService.VehicleType.STANDARD);
        assertEquals(40.0, standard.baseFare());
        assertEquals(60.0, standard.distanceFare());
        assertEquals(0.0, standard.timeFare());
        assertEquals(0.0, standard.minimumFareAdjustment());
        assertEquals(100.0, standard.totalFare());

        // Short STANDARD trip hits minimum fare 50
        FareService.FareBreakdown standardMin = service.calculateFareBreakdown(
                0.5, 20.0, FareService.VehicleType.STANDARD);
        assertEquals(40.0, standardMin.baseFare());
        assertEquals(6.0, standardMin.distanceFare());
        assertEquals(0.0, standardMin.timeFare());
        assertEquals(4.0, standardMin.minimumFareAdjustment());
        assertEquals(50.0, standardMin.totalFare());

        // AUTO: 30 + 9*km + 1*min, min 35
        FareService.FareBreakdown auto = service.calculateFareBreakdown(
                4.0, 10.0, FareService.VehicleType.AUTO);
        assertEquals(30.0, auto.baseFare());
        assertEquals(36.0, auto.distanceFare());
        assertEquals(10.0, auto.timeFare());
        assertEquals(0.0, auto.minimumFareAdjustment());
        assertEquals(76.0, auto.totalFare());

        // SEDAN: 55 + 15*km + 2*min, min 75
        FareService.FareBreakdown sedan = service.calculateFareBreakdown(
                6.0, 12.0, FareService.VehicleType.SEDAN);
        assertEquals(55.0, sedan.baseFare());
        assertEquals(90.0, sedan.distanceFare());
        assertEquals(24.0, sedan.timeFare());
        assertEquals(169.0, sedan.totalFare());

        // SUV: 75 + 19*km + 2.5*min, min 100
        FareService.FareBreakdown suv = service.calculateFareBreakdown(
                0.5, 2.0, FareService.VehicleType.SUV);
        assertEquals(75.0, suv.baseFare());
        assertEquals(9.5, suv.distanceFare());
        assertEquals(5.0, suv.timeFare());
        assertEquals(10.5, suv.minimumFareAdjustment());
        assertEquals(100.0, suv.totalFare());

        // Legacy single-arg method defaults to STANDARD with 0 duration
        Map<String, Object> legacy = service.calculateFare(5.0);
        assertEquals("STANDARD", legacy.get("vehicleType"));
        assertEquals(100.0, legacy.get("totalFare"));
    }

    @Test
    void fareServiceAndController_rejectInvalidInputsAndServeRates() {
        FareService service = new FareService();
        FareController controller = new FareController(service);

        assertThrows(IllegalArgumentException.class, () -> service.calculateFare(0.0));
        assertThrows(IllegalArgumentException.class, () -> service.calculateFare(-3.0));
        assertThrows(IllegalArgumentException.class, () -> service.calculateFare(Double.NaN));
        assertThrows(IllegalArgumentException.class, () ->
                service.calculateFareBreakdown(5.0, -1.0, FareService.VehicleType.AUTO));
        assertThrows(IllegalArgumentException.class, () ->
                FareService.VehicleType.fromValue("HELICOPTER"));

        ResponseEntity<List<Map<String, Object>>> ratesResp = controller.getVehicleRates();
        assertEquals(HttpStatus.OK, ratesResp.getStatusCode());
        assertNotNull(ratesResp.getBody());
        assertEquals(4, ratesResp.getBody().size());

        assertEquals(HttpStatus.BAD_REQUEST,
                controller.calculateFare(Map.of()).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                controller.calculateFare(Map.of("distanceKm", -5)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                controller.calculateFare(Map.of("distanceKm", "abc")).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                controller.calculateFare(Map.of("distanceKm", 5, "durationMinutes", -2)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,
                controller.calculateFare(Map.of("distanceKm", 5, "vehicleType", "UNKNOWN")).getStatusCode());

        ResponseEntity<?> okResp = controller.calculateFare(
                Map.of("distanceKm", 6, "durationMinutes", 10, "vehicleType", "sedan"));
        assertEquals(HttpStatus.OK, okResp.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) okResp.getBody();
        assertNotNull(body);
        assertEquals("SEDAN", body.get("vehicleType"));
        assertEquals(165.0, body.get("totalFare"));
    }

    @Test
    void rideBookingAndCompletion_preventsFareTampering_persistsBreakdown_andFinalizesOnComplete() {
        RideRepository rideRepo = mock(RideRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        DriverAssignmentService assignmentService = mock(DriverAssignmentService.class);

        User rider = makeUser(1L, "Rider1", User.Role.RIDER);
        User driver = makeUser(10L, "Driver10", User.Role.DRIVER);

        Map<Long, Ride> stored = new ConcurrentHashMap<>();
        AtomicLong idSeq = new AtomicLong(100);

        when(userRepo.findById(1L)).thenReturn(Optional.of(rider));
        when(userRepo.findById(10L)).thenReturn(Optional.of(driver));
        when(rideRepo.findByIdForUpdate(anyLong())).thenAnswer(inv ->
                Optional.ofNullable(stored.get((Long) inv.getArgument(0))));
        when(rideRepo.findByRiderId(1L)).thenAnswer(inv -> new ArrayList<>(stored.values()));
        when(rideRepo.findByDriverId(10L)).thenAnswer(inv -> new ArrayList<>(stored.values()));
        when(rideRepo.existsByDriverIdAndStatusIn(eq(10L), anyList())).thenReturn(false);
        when(rideRepo.save(any(Ride.class))).thenAnswer(inv -> {
            Ride r = inv.getArgument(0);
            if (r.getId() == null) {
                ReflectionTestUtils.setField(r, "id", idSeq.incrementAndGet());
            }
            stored.put(r.getId(), r);
            return r;
        });
        when(assignmentService.assignDriver(any(Ride.class))).thenAnswer(inv -> {
            Ride r = inv.getArgument(0);
            r.setDriver(driver);
            r.setStatus(Ride.RideStatus.ACCEPTED);
            stored.put(r.getId(), r);
            return driver;
        });

        RideController controller = new RideController(
                rideRepo, userRepo, new FareService(), assignmentService);

        // Client attempts to tamper with fare/estimatedFare/finalFare for SEDAN (6km, 10min = 165.0)
        Map<String, Object> tamperedRequest = new HashMap<>();
        tamperedRequest.put("riderId", 1L);
        tamperedRequest.put("pickupLocation", "A");
        tamperedRequest.put("dropLocation", "B");
        tamperedRequest.put("distanceKm", 6.0);
        tamperedRequest.put("durationMinutes", 10.0);
        tamperedRequest.put("vehicleType", "SEDAN");
        tamperedRequest.put("fare", 1.0);
        tamperedRequest.put("estimatedFare", 1.0);
        tamperedRequest.put("finalFare", 1.0);
        tamperedRequest.put("totalFare", 1.0);

        ResponseEntity<?> bookResp = controller.bookRide(jwtFor(1L, "RIDER"), tamperedRequest);
        assertEquals(HttpStatus.CREATED, bookResp.getStatusCode());

        @SuppressWarnings("unchecked")
        Map<String, Object> bookBody = (Map<String, Object>) bookResp.getBody();
        assertNotNull(bookBody);
        Long rideId = (Long) bookBody.get("rideId");
        assertEquals(165.0, bookBody.get("fare"));
        assertEquals(165.0, bookBody.get("estimatedFare"));
        assertEquals(false, bookBody.get("fareFinalized"));
        assertEquals("SEDAN", bookBody.get("vehicleType"));

        Ride saved = stored.get(rideId);
        assertEquals(165.0, saved.getEstimatedFare());
        assertNull(saved.getFinalFare());
        assertFalse(saved.isFareFinalized());
        assertEquals(55.0, saved.getBaseFare());
        assertEquals(90.0, saved.getDistanceFare());
        assertEquals(20.0, saved.getTimeFare());

        // Driver starts and completes ride -> fare is finalized
        assertEquals(HttpStatus.OK, controller.updateRideStatus(
                jwtFor(10L, "DRIVER"), rideId, 10L, Map.of("status", "ONGOING")).getStatusCode());
        ResponseEntity<?> completeResp = controller.updateRideStatus(
                jwtFor(10L, "DRIVER"), rideId, 10L, Map.of("status", "COMPLETED"));
        assertEquals(HttpStatus.OK, completeResp.getStatusCode());

        @SuppressWarnings("unchecked")
        Map<String, Object> completeBody = (Map<String, Object>) completeResp.getBody();
        assertNotNull(completeBody);
        assertEquals(true, completeBody.get("fareFinalized"));
        assertEquals(165.0, completeBody.get("finalFare"));
        assertEquals(165.0, completeBody.get("fare"));

        // Rider and Driver histories expose identical fare & breakdown
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> riderHistory = (List<Map<String, Object>>)
                controller.getRiderHistory(jwtFor(1L, "RIDER"), 1L).getBody();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> driverHistory = (List<Map<String, Object>>)
                controller.getDriverHistory(jwtFor(10L, "DRIVER"), 10L).getBody();

        assertNotNull(riderHistory);
        assertNotNull(driverHistory);
        assertEquals(riderHistory.get(0).get("finalFare"), driverHistory.get(0).get("finalFare"));
        assertEquals(riderHistory.get(0).get("fareBreakdown"), driverHistory.get(0).get("fareBreakdown"));

        // Reject invalid vehicleType or negative duration at booking
        assertEquals(HttpStatus.BAD_REQUEST, controller.bookRide(jwtFor(1L, "RIDER"), Map.of(
                "riderId", 1L, "pickupLocation", "A", "dropLocation", "B",
                "distanceKm", 5.0, "vehicleType", "INVALID")).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, controller.bookRide(jwtFor(1L, "RIDER"), Map.of(
                "riderId", 1L, "pickupLocation", "A", "dropLocation", "B",
                "distanceKm", 5.0, "durationMinutes", -5.0)).getStatusCode());
    }
}
