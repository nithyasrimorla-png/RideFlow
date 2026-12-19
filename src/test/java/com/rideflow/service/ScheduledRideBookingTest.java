package com.rideflow.service;

import com.rideflow.controller.RideController;
import com.rideflow.entity.DriverLocation;
import com.rideflow.entity.Ride;
import com.rideflow.entity.User;
import com.rideflow.repository.DriverLocationRepository;
import com.rideflow.repository.RideRepository;
import com.rideflow.repository.UserRepository;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScheduledRideBookingTest {

    private static Jwt jwtFor(Long userId, String role) {
        return new Jwt(
                "token-" + userId,
                Instant.now(),
                Instant.now().plusSeconds(3600),
                Map.of("alg", "HS256"),
                Map.of("sub", String.valueOf(userId), "role", role)
        );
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

    private static Ride makeRide(
            Long id,
            User rider,
            User driver,
            Ride.RideStatus status,
            boolean scheduled,
            LocalDateTime scheduledTime,
            Double lat,
            Double lon) {
        Ride r = new Ride();
        ReflectionTestUtils.setField(r, "id", id);
        r.setRider(rider);
        r.setDriver(driver);
        r.setPickupLocation("Pickup " + id);
        r.setDropLocation("Drop " + id);
        r.setFare(150.0);
        r.setStatus(status);
        r.setScheduled(scheduled);
        r.setScheduledTime(scheduledTime);
        r.setPickupLatitude(lat);
        r.setPickupLongitude(lon);
        return r;
    }

    private static DriverLocation makeLocation(User driver, double lat, double lon, LocalDateTime updatedAt) {
        DriverLocation dl = new DriverLocation();
        dl.setDriver(driver);
        dl.setLatitude(lat);
        dl.setLongitude(lon);
        ReflectionTestUtils.setField(dl, "updatedAt", updatedAt);
        return dl;
    }

    private static Ride copyRideForTest(Ride src) {
        if (src == null) return null;
        Ride copy = makeRide(
                src.getId(),
                src.getRider(),
                src.getDriver(),
                src.getStatus(),
                src.isScheduled(),
                src.getScheduledTime(),
                src.getPickupLatitude(),
                src.getPickupLongitude()
        );
        ReflectionTestUtils.setField(copy, "createdAt", src.getCreatedAt());
        return copy;
    }

    @Test
    void bookRide_validatesScheduledRequests_andSkipsImmediateAssignmentForScheduled() {
        RideRepository rideRepo = mock(RideRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        DriverAssignmentService assignmentService = mock(DriverAssignmentService.class);

        User rider = makeRider(1L, "Rider1");
        User driver = makeDriver(10L, "Driver1", true);
        when(userRepo.findById(1L)).thenReturn(Optional.of(rider));

        AtomicLong idSeq = new AtomicLong(100);
        when(rideRepo.save(any(Ride.class))).thenAnswer(inv -> {
            Ride r = inv.getArgument(0);
            if (r.getId() == null) {
                ReflectionTestUtils.setField(r, "id", idSeq.incrementAndGet());
            }
            return r;
        });

        RideController controller = new RideController(
                rideRepo, userRepo, new FareService(), assignmentService);
        Jwt riderJwt = jwtFor(1L, "RIDER");

        // Missing scheduledTime
        ResponseEntity<?> missingTime = controller.bookRide(riderJwt, Map.of(
                "riderId", 1L,
                "pickupLocation", "A",
                "dropLocation", "B",
                "distanceKm", 5.0,
                "bookingType", "SCHEDULED"
        ));
        assertEquals(HttpStatus.BAD_REQUEST, missingTime.getStatusCode());

        // Invalid format
        ResponseEntity<?> badFormat = controller.bookRide(riderJwt, Map.of(
                "riderId", 1L,
                "pickupLocation", "A",
                "dropLocation", "B",
                "distanceKm", 5.0,
                "bookingType", "SCHEDULED",
                "scheduledTime", "not-a-date"
        ));
        assertEquals(HttpStatus.BAD_REQUEST, badFormat.getStatusCode());

        // Past scheduledTime
        ResponseEntity<?> pastTime = controller.bookRide(riderJwt, Map.of(
                "riderId", 1L,
                "pickupLocation", "A",
                "dropLocation", "B",
                "distanceKm", 5.0,
                "bookingType", "SCHEDULED",
                "scheduledTime", LocalDateTime.now().minusMinutes(5).toString()
        ));
        assertEquals(HttpStatus.BAD_REQUEST, pastTime.getStatusCode());

        // Contradictory NOW + scheduledTime
        ResponseEntity<?> conflictNow = controller.bookRide(riderJwt, Map.of(
                "riderId", 1L,
                "pickupLocation", "A",
                "dropLocation", "B",
                "distanceKm", 5.0,
                "bookingType", "NOW",
                "scheduledTime", LocalDateTime.now().plusHours(2).toString()
        ));
        assertEquals(HttpStatus.BAD_REQUEST, conflictNow.getStatusCode());

        // Valid future scheduled booking -> saved REQUESTED, assignDriver NOT called
        String futureIso = LocalDateTime.now().plusHours(3).withNano(0).toString();
        ResponseEntity<?> validScheduled = controller.bookRide(riderJwt, Map.of(
                "riderId", 1L,
                "pickupLocation", "A",
                "dropLocation", "B",
                "distanceKm", 5.0,
                "bookingType", "SCHEDULED",
                "scheduled", true,
                "scheduledTime", futureIso
        ));
        assertEquals(HttpStatus.CREATED, validScheduled.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> schedBody = (Map<String, Object>) validScheduled.getBody();
        assertNotNull(schedBody);
        assertEquals(true, schedBody.get("scheduled"));
        assertEquals(futureIso, schedBody.get("scheduledTime"));
        assertEquals("Not assigned", schedBody.get("driverName"));
        assertEquals("REQUESTED", schedBody.get("status"));
        verify(assignmentService, never()).assignDriver(any());

        // Immediate booking still calls assignDriver
        when(assignmentService.assignDriver(any(Ride.class))).thenAnswer(inv -> {
            Ride r = inv.getArgument(0);
            r.setDriver(driver);
            r.setStatus(Ride.RideStatus.ACCEPTED);
            return driver;
        });
        ResponseEntity<?> immediate = controller.bookRide(riderJwt, Map.of(
                "riderId", 1L,
                "pickupLocation", "A",
                "dropLocation", "B",
                "distanceKm", 5.0,
                "bookingType", "NOW"
        ));
        assertEquals(HttpStatus.CREATED, immediate.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> immBody = (Map<String, Object>) immediate.getBody();
        assertNotNull(immBody);
        assertEquals(false, immBody.get("scheduled"));
        assertEquals("Driver1", immBody.get("driverName"));
        verify(assignmentService, times(1)).assignDriver(any());
    }

    @Test
    void futureScheduledRides_excludedFromImmediateQueueAvailableListAndDriverAcceptance() {
        RideRepository rideRepo = mock(RideRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        DriverLocationRepository locRepo = mock(DriverLocationRepository.class);

        User rider = makeRider(1L, "Rider1");
        User driver = makeDriver(10L, "Driver1", true);
        Ride futureRide = makeRide(
                200L, rider, null, Ride.RideStatus.REQUESTED,
                true, LocalDateTime.now().plusHours(2), 12.9716, 77.5946);

        when(userRepo.findById(10L)).thenReturn(Optional.of(driver));
        when(userRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(driver));
        when(rideRepo.existsByDriverIdAndStatusIn(eq(10L), anyList())).thenReturn(false);
        when(rideRepo.findByIdForUpdate(200L)).thenReturn(Optional.of(futureRide));

        // Immediate dispatch queue returns empty because future scheduled ride is excluded
        when(rideRepo.findEligiblePendingRides(eq(Ride.RideStatus.REQUESTED), any(LocalDateTime.class)))
                .thenReturn(List.of());
        when(rideRepo.findUpcomingScheduledRides(eq(Ride.RideStatus.REQUESTED), any(LocalDateTime.class)))
                .thenReturn(List.of(futureRide));

        DriverAssignmentService assignmentService = new DriverAssignmentService(userRepo, rideRepo, locRepo);

        // Neither assignDriver nor assignOldestPendingRide assigns the future ride
        assertNull(assignmentService.assignDriver(futureRide));
        assertNull(assignmentService.assignOldestPendingRide(10L));
        verify(rideRepo, never()).save(futureRide);

        RideController controller = new RideController(
                rideRepo, userRepo, new FareService(), assignmentService);
        Jwt driverJwt = jwtFor(10L, "DRIVER");

        // Available rides list excludes future scheduled rides
        ResponseEntity<?> availableResp = controller.getAvailableRides(driverJwt, 10L);
        assertEquals(HttpStatus.OK, availableResp.getStatusCode());
        assertEquals(List.of(), availableResp.getBody());

        // Scheduled rides endpoint returns it separately with scheduled metadata
        ResponseEntity<?> scheduledResp = controller.getScheduledRides(driverJwt, 10L);
        assertEquals(HttpStatus.OK, scheduledResp.getStatusCode());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> scheduledList = (List<Map<String, Object>>) scheduledResp.getBody();
        assertNotNull(scheduledList);
        assertEquals(1, scheduledList.size());
        assertEquals(200L, scheduledList.get(0).get("rideId"));
        assertEquals(true, scheduledList.get(0).get("scheduled"));

        // Driver cannot accept future scheduled ride before eligibility
        ResponseEntity<?> acceptResp = controller.acceptRide(driverJwt, 200L, 10L);
        assertEquals(HttpStatus.CONFLICT, acceptResp.getStatusCode());
        verify(rideRepo, never()).assignDriverIfAvailable(any(), any(), any(), any(), any(), any());
    }

    @Test
    void dispatchDueScheduledRides_assignsNearestEligibleDriverWhenTimeArrives() {
        RideRepository rideRepo = mock(RideRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        DriverLocationRepository locRepo = mock(DriverLocationRepository.class);

        User rider = makeRider(1L, "Rider1");
        User farDriver = makeDriver(10L, "FarDriver", true);
        User nearDriver = makeDriver(20L, "NearDriver", true);
        LocalDateTime now = LocalDateTime.now();

        Ride dueRide = makeRide(
                300L, rider, null, Ride.RideStatus.REQUESTED,
                true, now.minusSeconds(10), 12.9716, 77.5946);

        when(rideRepo.findDueScheduledRides(eq(Ride.RideStatus.REQUESTED), any(LocalDateTime.class)))
                .thenReturn(List.of(dueRide));
        when(userRepo.findByRoleAndAvailableOrderByIdAsc(User.Role.DRIVER, true))
                .thenReturn(List.of(farDriver, nearDriver));
        when(rideRepo.findBusyDriverIds(anyCollection(), anyList())).thenReturn(List.of());
        when(locRepo.findByDriverIdIn(anyCollection())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Collection<Long> ids = (Collection<Long>) inv.getArgument(0);
            List<DriverLocation> list = new ArrayList<>();
            if (ids.contains(10L)) list.add(makeLocation(farDriver, 13.08, 77.70, now.minusSeconds(5)));
            if (ids.contains(20L)) list.add(makeLocation(nearDriver, 12.9718, 77.5948, now.minusSeconds(5)));
            return list;
        });
        when(rideRepo.findByIdForUpdate(300L)).thenReturn(Optional.of(dueRide));
        when(userRepo.findByIdForUpdate(20L)).thenReturn(Optional.of(nearDriver));
        when(rideRepo.existsByDriverIdAndStatusIn(eq(20L), anyList())).thenReturn(false);
        when(rideRepo.save(any(Ride.class))).thenAnswer(inv -> inv.getArgument(0));

        DriverAssignmentService assignmentService = new DriverAssignmentService(userRepo, rideRepo, locRepo);
        List<Ride> dispatched = assignmentService.dispatchDueScheduledRides();

        assertEquals(1, dispatched.size());
        assertEquals(Ride.RideStatus.ACCEPTED, dueRide.getStatus());
        assertEquals(20L, dueRide.getDriver().getId());
    }

    @Test
    void cancelRide_allowsCancellingScheduledBeforeActive_andBlocksOngoing() {
        RideRepository rideRepo = mock(RideRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        DriverAssignmentService assignmentService = mock(DriverAssignmentService.class);

        User rider = makeRider(1L, "Rider1");
        Ride scheduledPending = makeRide(
                400L, rider, null, Ride.RideStatus.REQUESTED,
                true, LocalDateTime.now().plusHours(4), 12.97, 77.59);

        when(rideRepo.findByIdForUpdate(400L)).thenReturn(Optional.of(scheduledPending));
        when(userRepo.findById(1L)).thenReturn(Optional.of(rider));
        when(rideRepo.save(any(Ride.class))).thenAnswer(inv -> inv.getArgument(0));

        RideController controller = new RideController(
                rideRepo, userRepo, new FareService(), assignmentService);

        ResponseEntity<?> cancelResp = controller.cancelRide(jwtFor(1L, "RIDER"), 400L, 1L);
        assertEquals(HttpStatus.OK, cancelResp.getStatusCode());
        assertEquals(Ride.RideStatus.CANCELLED, scheduledPending.getStatus());
        verify(assignmentService, never()).assignOldestPendingRide(any());

        // Active ONGOING scheduled ride cannot be cancelled
        Ride ongoingScheduled = makeRide(
                401L, rider, makeDriver(10L, "Driver", true), Ride.RideStatus.ONGOING,
                true, LocalDateTime.now().minusMinutes(5), 12.97, 77.59);
        when(rideRepo.findByIdForUpdate(401L)).thenReturn(Optional.of(ongoingScheduled));

        ResponseEntity<?> rejectResp = controller.cancelRide(jwtFor(1L, "RIDER"), 401L, 1L);
        assertEquals(HttpStatus.BAD_REQUEST, rejectResp.getStatusCode());
    }

    @Test
    void concurrentScheduledDispatchPendingDispatchAndAccept_neverDoubleAssignsOrViolatesLockOrder() throws Exception {
        ConcurrentHashMap<Long, User> users = new ConcurrentHashMap<>();
        ConcurrentHashMap<Long, Ride> rides = new ConcurrentHashMap<>();
        ConcurrentHashMap<Long, DriverLocation> locations = new ConcurrentHashMap<>();
        ConcurrentHashMap<Long, ReentrantLock> userLocks = new ConcurrentHashMap<>();
        ConcurrentHashMap<Long, ReentrantLock> rideLocks = new ConcurrentHashMap<>();
        ThreadLocal<List<ReentrantLock>> heldLocks = ThreadLocal.withInitial(ArrayList::new);
        ThreadLocal<List<String>> heldNames = ThreadLocal.withInitial(ArrayList::new);
        AtomicInteger lockOrderViolations = new AtomicInteger(0);

        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
                List<ReentrantLock> locks = heldLocks.get();
                for (int i = locks.size() - 1; i >= 0; i--) locks.get(i).unlock();
                locks.clear();
                heldNames.get().clear();
            }

            @Override
            public void rollback(TransactionStatus status) {
                commit(status);
            }
        };
        TransactionTemplate txTemplate = new TransactionTemplate(txManager);

        User rider = makeRider(1L, "Rider1");
        User driver1 = makeDriver(10L, "Driver1", true);
        User driver2 = makeDriver(20L, "Driver2", true);
        users.put(1L, rider);
        users.put(10L, driver1);
        users.put(20L, driver2);

        LocalDateTime now = LocalDateTime.now();
        locations.put(10L, makeLocation(driver1, 12.9717, 77.5947, now.minusSeconds(5)));
        locations.put(20L, makeLocation(driver2, 12.9720, 77.5950, now.minusSeconds(5)));

        // Due scheduled ride + one future scheduled ride that must NEVER be assigned
        Ride dueScheduled = makeRide(
                500L, rider, null, Ride.RideStatus.REQUESTED,
                true, now.minusSeconds(2), 12.9716, 77.5946);
        Ride futureScheduled = makeRide(
                501L, rider, null, Ride.RideStatus.REQUESTED,
                true, now.plusHours(2), 12.9716, 77.5946);
        rides.put(500L, dueScheduled);
        rides.put(501L, futureScheduled);

        UserRepository userRepo = (UserRepository) Proxy.newProxyInstance(
                UserRepository.class.getClassLoader(),
                new Class<?>[]{UserRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findById" -> Optional.ofNullable(users.get((Long) args[0]));
                    case "findByIdForUpdate" -> {
                        Long id = (Long) args[0];
                        ReentrantLock lock = userLocks.computeIfAbsent(id, k -> new ReentrantLock());
                        lock.lock();
                        heldLocks.get().add(lock);
                        heldNames.get().add("user:" + id);
                        yield Optional.ofNullable(users.get(id));
                    }
                    case "findByRoleAndAvailableOrderByIdAsc" -> users.values().stream()
                            .filter(u -> u.getRole() == args[0] && u.isAvailable() == (Boolean) args[1])
                            .sorted(Comparator.comparingLong(User::getId))
                            .toList();
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        RideRepository rideRepo = (RideRepository) Proxy.newProxyInstance(
                RideRepository.class.getClassLoader(),
                new Class<?>[]{RideRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findById" -> Optional.ofNullable(copyRideForTest(rides.get((Long) args[0])));
                    case "findByIdForUpdate" -> {
                        Long id = (Long) args[0];
                        for (String n : heldNames.get()) {
                            if (n.startsWith("user:")) lockOrderViolations.incrementAndGet();
                        }
                        ReentrantLock lock = rideLocks.computeIfAbsent(id, k -> new ReentrantLock());
                        lock.lock();
                        heldLocks.get().add(lock);
                        heldNames.get().add("ride:" + id);
                        yield Optional.ofNullable(copyRideForTest(rides.get(id)));
                    }
                    case "findDueScheduledRides" -> rides.values().stream()
                            .filter(r -> r.getStatus() == args[0] && r.getDriver() == null
                                    && r.isScheduled() && r.isEligibleForDispatch((LocalDateTime) args[1]))
                            .map(ScheduledRideBookingTest::copyRideForTest)
                            .toList();
                    case "findEligiblePendingRides" -> rides.values().stream()
                            .filter(r -> r.getStatus() == args[0] && r.getDriver() == null
                                    && r.isEligibleForDispatch((LocalDateTime) args[1]))
                            .sorted(Comparator.comparing(Ride::getCreatedAt).thenComparingLong(Ride::getId))
                            .map(ScheduledRideBookingTest::copyRideForTest)
                            .toList();
                    case "existsByDriverIdAndStatusIn" -> {
                        Long driverId = (Long) args[0];
                        @SuppressWarnings("unchecked")
                        List<Ride.RideStatus> statuses = (List<Ride.RideStatus>) args[1];
                        yield rides.values().stream().anyMatch(r ->
                                r.getDriver() != null && r.getDriver().getId().equals(driverId)
                                        && statuses.contains(r.getStatus()));
                    }
                    case "findBusyDriverIds" -> {
                        @SuppressWarnings("unchecked")
                        Collection<Long> ids = (Collection<Long>) args[0];
                        @SuppressWarnings("unchecked")
                        List<Ride.RideStatus> statuses = (List<Ride.RideStatus>) args[1];
                        yield rides.values().stream()
                                .filter(r -> r.getDriver() != null && ids.contains(r.getDriver().getId())
                                        && statuses.contains(r.getStatus()))
                                .map(r -> r.getDriver().getId())
                                .distinct()
                                .toList();
                    }
                    case "save" -> {
                        Ride r = (Ride) args[0];
                        rides.put(r.getId(), copyRideForTest(r));
                        yield copyRideForTest(r);
                    }
                    case "assignDriverIfAvailable" -> {
                        Long rideId = (Long) args[0];
                        User driver = (User) args[1];
                        Long driverId = (Long) args[2];
                        Ride.RideStatus req = (Ride.RideStatus) args[3];
                        Ride.RideStatus acc = (Ride.RideStatus) args[4];
                        LocalDateTime t = (LocalDateTime) args[5];
                        Ride r = rides.get(rideId);
                        User u = users.get(driverId);
                        if (r != null && u != null && u.isAvailable()
                                && r.getStatus() == req && r.getDriver() == null
                                && r.isEligibleForDispatch(t)) {
                            r.setDriver(driver);
                            r.setStatus(acc);
                            yield 1;
                        }
                        yield 0;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        DriverLocationRepository locRepo = (DriverLocationRepository) Proxy.newProxyInstance(
                DriverLocationRepository.class.getClassLoader(),
                new Class<?>[]{DriverLocationRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findByDriverIdIn" -> {
                        @SuppressWarnings("unchecked")
                        Collection<Long> ids = (Collection<Long>) args[0];
                        yield ids.stream().map(locations::get).filter(Objects::nonNull).toList();
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        DriverAssignmentService assignmentService = new DriverAssignmentService(
                userRepo, rideRepo, locRepo, txTemplate);
        RideController controller = new RideController(
                rideRepo, userRepo, new FareService(), assignmentService, txTemplate);

        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch ready = new CountDownLatch(3);
        CountDownLatch start = new CountDownLatch(1);

        Future<List<Ride>> schedFuture = pool.submit(() -> {
            ready.countDown();
            assertTrue(start.await(5, TimeUnit.SECONDS));
            return assignmentService.dispatchDueScheduledRides();
        });
        Future<Ride> pendingFuture = pool.submit(() -> {
            ready.countDown();
            assertTrue(start.await(5, TimeUnit.SECONDS));
            return assignmentService.assignOldestPendingRide(10L);
        });
        Future<ResponseEntity<?>> acceptFuture = pool.submit(() -> {
            ready.countDown();
            assertTrue(start.await(5, TimeUnit.SECONDS));
            return txTemplate.execute(s -> controller.acceptRide(jwtFor(20L, "DRIVER"), 500L, 20L));
        });

        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();

        List<Ride> schedRes = schedFuture.get(10, TimeUnit.SECONDS);
        Ride pendingRes = pendingFuture.get(10, TimeUnit.SECONDS);
        ResponseEntity<?> acceptRes = acceptFuture.get(10, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertEquals(0, lockOrderViolations.get());

        // Due scheduled ride assigned exactly once; future scheduled ride untouched
        assertEquals(Ride.RideStatus.ACCEPTED, rides.get(500L).getStatus());
        assertNotNull(rides.get(500L).getDriver());
        assertEquals(Ride.RideStatus.REQUESTED, rides.get(501L).getStatus());
        assertNull(rides.get(501L).getDriver());

        int winners = (schedRes.isEmpty() ? 0 : 1)
                + (pendingRes != null ? 1 : 0)
                + (acceptRes.getStatusCode() == HttpStatus.OK ? 1 : 0);
        assertEquals(1, winners, "Exactly one concurrent path may assign ride 500");
    }
}
