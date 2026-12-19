package com.rideflow.service;

import com.rideflow.controller.DriverController;
import com.rideflow.controller.RideController;
import com.rideflow.entity.DriverLocation;
import com.rideflow.entity.Ride;
import com.rideflow.entity.User;
import com.rideflow.repository.DriverLocationRepository;
import com.rideflow.repository.RideRepository;
import com.rideflow.repository.UserRepository;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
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

/**
 * Concurrency, lock-ordering, FIFO, and proximity-dispatch tests for
 * {@link DriverAssignmentService}, {@link RideController}, and {@link DriverController}.
 *
 * <p>Note: Because a live MySQL / Testcontainers environment is not assumed here,
 * multi-threaded tests use an in-memory row-locking repository harness that enforces
 * single-row {@code PESSIMISTIC_WRITE} lock semantics and verifies lock-order invariants
 * ({@code rides(id) -> users(id)}). Real MySQL InnoDB gap/next-key locking still
 * requires integration testing against MySQL.
 */
class DriverAssignmentServiceConcurrencyTest {

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static User makeDriver(Long id, String name, boolean available) {
        User u = new User();
        u.setId(id);
        u.setName(name);
        u.setEmail(name.toLowerCase().replace(" ", "") + "@test.com");
        u.setPassword("secret");
        u.setRole(User.Role.DRIVER);
        u.setAvailable(available);
        return u;
    }

    private static User makeRider(Long id, String name) {
        User u = new User();
        u.setId(id);
        u.setName(name);
        u.setEmail(name.toLowerCase().replace(" ", "") + "@test.com");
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
            Double lon,
            LocalDateTime createdAt) {
        Ride r = new Ride();
        ReflectionTestUtils.setField(r, "id", id);
        r.setRider(rider);
        r.setDriver(driver);
        r.setPickupLocation("Pickup " + id);
        r.setDropLocation("Drop " + id);
        r.setFare(100.0);
        r.setStatus(status);
        r.setPickupLatitude(lat);
        r.setPickupLongitude(lon);
        ReflectionTestUtils.setField(r, "createdAt", createdAt);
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

    private static Jwt jwtFor(Long userId, String role) {
        return new Jwt(
                "token-" + userId,
                Instant.now(),
                Instant.now().plusSeconds(3600),
                Map.of("alg", "HS256"),
                Map.of("sub", String.valueOf(userId), "role", role)
        );
    }

    private static User copyUser(User src) {
        if (src == null) return null;
        User copy = new User();
        copy.setId(src.getId());
        copy.setName(src.getName());
        copy.setEmail(src.getEmail());
        copy.setPassword(src.getPassword());
        copy.setPhone(src.getPhone());
        copy.setRole(src.getRole());
        copy.setAvailable(src.isAvailable());
        ReflectionTestUtils.setField(copy, "createdAt", src.getCreatedAt());
        return copy;
    }

    private static Ride copyRide(Ride src) {
        if (src == null) return null;
        Ride copy = new Ride();
        ReflectionTestUtils.setField(copy, "id", src.getId());
        copy.setRider(copyUser(src.getRider()));
        copy.setDriver(copyUser(src.getDriver()));
        copy.setPickupLocation(src.getPickupLocation());
        copy.setDropLocation(src.getDropLocation());
        copy.setPickupLatitude(src.getPickupLatitude());
        copy.setPickupLongitude(src.getPickupLongitude());
        copy.setFare(src.getFare());
        copy.setStatus(src.getStatus());
        ReflectionTestUtils.setField(copy, "createdAt", src.getCreatedAt());
        return copy;
    }

    /**
     * In-memory transactional store simulating InnoDB row locks and verifying that
     * no transaction ever acquires a {@code rides} lock while holding a {@code users} lock.
     */
    private static final class InMemoryLockingHarness {
        final ConcurrentHashMap<Long, User> users = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, Ride> rides = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, DriverLocation> locations = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, ReentrantLock> userLocks = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, ReentrantLock> rideLocks = new ConcurrentHashMap<>();
        final AtomicLong rideIdSeq = new AtomicLong(100);

        final ThreadLocal<List<ReentrantLock>> heldLocks = ThreadLocal.withInitial(ArrayList::new);
        final ThreadLocal<List<String>> heldLockNames = ThreadLocal.withInitial(ArrayList::new);
        final AtomicInteger lockOrderViolations = new AtomicInteger(0);

        final TransactionTemplate transactionTemplate;
        final UserRepository userRepository;
        final RideRepository rideRepository;
        final DriverLocationRepository locationRepository;

        InMemoryLockingHarness() {
            PlatformTransactionManager txManager = new PlatformTransactionManager() {
                @Override
                public TransactionStatus getTransaction(TransactionDefinition definition) {
                    return new SimpleTransactionStatus();
                }

                @Override
                public void commit(TransactionStatus status) {
                    releaseHeldLocks();
                }

                @Override
                public void rollback(TransactionStatus status) {
                    releaseHeldLocks();
                }
            };
            this.transactionTemplate = new TransactionTemplate(txManager);

            this.userRepository = (UserRepository) Proxy.newProxyInstance(
                    UserRepository.class.getClassLoader(),
                    new Class<?>[]{UserRepository.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "findById" -> Optional.ofNullable(copyUser(users.get((Long) args[0])));
                        case "findByIdForUpdate" -> {
                            Long id = (Long) args[0];
                            lockUser(id);
                            yield Optional.ofNullable(copyUser(users.get(id)));
                        }
                        case "findByRoleAndAvailableOrderByIdAsc", "findByRoleAndAvailable" -> {
                            User.Role role = (User.Role) args[0];
                            boolean available = (Boolean) args[1];
                            yield users.values().stream()
                                    .filter(u -> u.getRole() == role && u.isAvailable() == available)
                                    .sorted(Comparator.comparingLong(User::getId))
                                    .map(DriverAssignmentServiceConcurrencyTest::copyUser)
                                    .toList();
                        }
                        case "save" -> {
                            User u = (User) args[0];
                            users.put(u.getId(), copyUser(u));
                            yield copyUser(u);
                        }
                        default -> throw new UnsupportedOperationException("UserRepository." + method.getName());
                    }
            );

            this.rideRepository = (RideRepository) Proxy.newProxyInstance(
                    RideRepository.class.getClassLoader(),
                    new Class<?>[]{RideRepository.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "findById" -> Optional.ofNullable(copyRide(rides.get((Long) args[0])));
                        case "findByIdForUpdate" -> {
                            Long id = (Long) args[0];
                            lockRide(id);
                            yield Optional.ofNullable(copyRide(rides.get(id)));
                        }
                        case "findByStatusAndDriverIsNullOrderByCreatedAtAscIdAsc" -> {
                            Ride.RideStatus status = (Ride.RideStatus) args[0];
                            yield rides.values().stream()
                                    .filter(r -> r.getStatus() == status && r.getDriver() == null)
                                    .sorted(Comparator.comparing(Ride::getCreatedAt)
                                            .thenComparingLong(Ride::getId))
                                    .map(DriverAssignmentServiceConcurrencyTest::copyRide)
                                    .toList();
                        }
                        case "findEligiblePendingRides" -> {
                            Ride.RideStatus status = (Ride.RideStatus) args[0];
                            LocalDateTime eligibleBefore = (LocalDateTime) args[1];
                            yield rides.values().stream()
                                    .filter(r -> r.getStatus() == status
                                            && r.getDriver() == null
                                            && r.isEligibleForDispatch(eligibleBefore))
                                    .sorted(Comparator.comparing(Ride::getCreatedAt)
                                            .thenComparingLong(Ride::getId))
                                    .map(DriverAssignmentServiceConcurrencyTest::copyRide)
                                    .toList();
                        }
                        case "existsByDriverIdAndStatusIn" -> {
                            Long driverId = (Long) args[0];
                            @SuppressWarnings("unchecked")
                            List<Ride.RideStatus> statuses = (List<Ride.RideStatus>) args[1];
                            yield rides.values().stream()
                                    .anyMatch(r -> r.getDriver() != null
                                            && r.getDriver().getId().equals(driverId)
                                            && statuses.contains(r.getStatus()));
                        }
                        case "findBusyDriverIds" -> {
                            @SuppressWarnings("unchecked")
                            Collection<Long> driverIds = (Collection<Long>) args[0];
                            @SuppressWarnings("unchecked")
                            List<Ride.RideStatus> statuses = (List<Ride.RideStatus>) args[1];
                            yield rides.values().stream()
                                    .filter(r -> r.getDriver() != null
                                            && driverIds.contains(r.getDriver().getId())
                                            && statuses.contains(r.getStatus()))
                                    .map(r -> r.getDriver().getId())
                                    .distinct()
                                    .toList();
                        }
                        case "save" -> {
                            Ride r = (Ride) args[0];
                            if (r.getId() == null) {
                                ReflectionTestUtils.setField(r, "id", rideIdSeq.incrementAndGet());
                            }
                            rides.put(r.getId(), copyRide(r));
                            yield copyRide(r);
                        }
                        case "assignDriverIfAvailable" -> {
                            Long rideId = (Long) args[0];
                            User driver = (User) args[1];
                            Long driverId = (Long) args[2];
                            Ride.RideStatus requestedStatus = (Ride.RideStatus) args[3];
                            Ride.RideStatus acceptedStatus = (Ride.RideStatus) args[4];
                            LocalDateTime now = (LocalDateTime) args[5];
                            Ride r = rides.get(rideId);
                            User u = users.get(driverId);
                            if (r != null && u != null && u.isAvailable()
                                    && r.getStatus() == requestedStatus && r.getDriver() == null
                                    && r.isEligibleForDispatch(now)) {
                                r.setDriver(copyUser(driver));
                                r.setStatus(acceptedStatus);
                                yield 1;
                            }
                            yield 0;
                        }
                        default -> throw new UnsupportedOperationException("RideRepository." + method.getName());
                    }
            );

            this.locationRepository = (DriverLocationRepository) Proxy.newProxyInstance(
                    DriverLocationRepository.class.getClassLoader(),
                    new Class<?>[]{DriverLocationRepository.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "findByDriverIdIn" -> {
                            @SuppressWarnings("unchecked")
                            Collection<Long> ids = (Collection<Long>) args[0];
                            yield ids.stream()
                                    .map(locations::get)
                                    .filter(Objects::nonNull)
                                    .toList();
                        }
                        case "findByDriverId" -> Optional.ofNullable(locations.get((Long) args[0]));
                        default -> throw new UnsupportedOperationException("DriverLocationRepository." + method.getName());
                    }
            );
        }

        private void lockRide(Long rideId) {
            for (String held : heldLockNames.get()) {
                if (held.startsWith("user:")) {
                    lockOrderViolations.incrementAndGet();
                }
            }
            ReentrantLock lock = rideLocks.computeIfAbsent(rideId, id -> new ReentrantLock());
            lock.lock();
            heldLocks.get().add(lock);
            heldLockNames.get().add("ride:" + rideId);
        }

        private void lockUser(Long userId) {
            ReentrantLock lock = userLocks.computeIfAbsent(userId, id -> new ReentrantLock());
            lock.lock();
            heldLocks.get().add(lock);
            heldLockNames.get().add("user:" + userId);
        }

        private void releaseHeldLocks() {
            List<ReentrantLock> locks = heldLocks.get();
            for (int i = locks.size() - 1; i >= 0; i--) {
                locks.get(i).unlock();
            }
            locks.clear();
            heldLockNames.get().clear();
        }
    }

    // -------------------------------------------------------------------------
    // 1. Lock-order & transaction-boundary verification
    // -------------------------------------------------------------------------

    @Test
    void assignDriver_locksRideBeforeSingleSelectedDriver_andDoesNotLockAllDrivers() {
        UserRepository userRepo = mock(UserRepository.class);
        RideRepository rideRepo = mock(RideRepository.class);
        DriverLocationRepository locRepo = mock(DriverLocationRepository.class);

        User rider = makeRider(1L, "Rider");
        User farDriver = makeDriver(10L, "FarDriver", true);
        User nearDriver = makeDriver(20L, "NearDriver", true);
        Ride ride = makeRide(100L, rider, null, Ride.RideStatus.REQUESTED,
                12.9716, 77.5946, LocalDateTime.now().minusSeconds(10));

        LocalDateTime now = LocalDateTime.now();
        when(userRepo.findByRoleAndAvailableOrderByIdAsc(User.Role.DRIVER, true))
                .thenReturn(List.of(farDriver, nearDriver));
        when(rideRepo.findBusyDriverIds(anyCollection(), anyList())).thenReturn(List.of());
        when(locRepo.findByDriverIdIn(anyCollection())).thenReturn(List.of(
                makeLocation(farDriver, 13.05, 77.65, now.minusSeconds(10)),
                makeLocation(nearDriver, 12.9720, 77.5950, now.minusSeconds(10))
        ));
        when(rideRepo.findByIdForUpdate(100L)).thenReturn(Optional.of(ride));
        when(userRepo.findByIdForUpdate(20L)).thenReturn(Optional.of(nearDriver));
        when(rideRepo.existsByDriverIdAndStatusIn(eq(20L), anyList())).thenReturn(false);
        when(rideRepo.save(any(Ride.class))).thenAnswer(inv -> inv.getArgument(0));

        DriverAssignmentService service = new DriverAssignmentService(userRepo, rideRepo, locRepo);
        User assigned = service.assignDriver(ride);

        assertNotNull(assigned);
        assertEquals(20L, assigned.getId());

        InOrder inOrder = inOrder(rideRepo, userRepo);
        inOrder.verify(rideRepo).findByIdForUpdate(100L);
        inOrder.verify(userRepo).findByIdForUpdate(20L);
        verify(userRepo, never()).findByIdForUpdate(10L);
    }

    @Test
    void acceptRide_locksRideBeforeDriver_andUsesConditionalUpdate() {
        UserRepository userRepo = mock(UserRepository.class);
        RideRepository rideRepo = mock(RideRepository.class);
        FareService fareService = mock(FareService.class);
        DriverAssignmentService assignmentService = mock(DriverAssignmentService.class);

        User rider = makeRider(1L, "Rider");
        User driver = makeDriver(5L, "Driver5", true);
        Ride ride = makeRide(55L, rider, null, Ride.RideStatus.REQUESTED,
                12.97, 77.59, LocalDateTime.now().minusSeconds(30));

        when(rideRepo.findByIdForUpdate(55L)).thenReturn(Optional.of(ride));
        when(userRepo.findByIdForUpdate(5L)).thenReturn(Optional.of(driver));
        when(rideRepo.existsByDriverIdAndStatusIn(eq(5L), anyList())).thenReturn(false);
        when(rideRepo.assignDriverIfAvailable(
                eq(55L), eq(driver), eq(5L),
                eq(Ride.RideStatus.REQUESTED), eq(Ride.RideStatus.ACCEPTED), any(LocalDateTime.class)))
                .thenReturn(1);

        RideController controller = new RideController(
                rideRepo, userRepo, fareService, assignmentService);

        ResponseEntity<?> response = controller.acceptRide(jwtFor(5L, "DRIVER"), 55L, 5L);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        InOrder inOrder = inOrder(rideRepo, userRepo);
        inOrder.verify(rideRepo).findByIdForUpdate(55L);
        inOrder.verify(userRepo).findByIdForUpdate(5L);
        inOrder.verify(rideRepo).assignDriverIfAvailable(
                eq(55L), eq(driver), eq(5L),
                eq(Ride.RideStatus.REQUESTED), eq(Ride.RideStatus.ACCEPTED), any(LocalDateTime.class));
    }

    // -------------------------------------------------------------------------
    // 2. GPS freshness, coordinate validation, and legacy fallback rules
    // -------------------------------------------------------------------------

    @Test
    void assignDriver_rejectsFutureStaleAndMissingGps_andInvalidCoordsNeverFallback() {
        UserRepository userRepo = mock(UserRepository.class);
        RideRepository rideRepo = mock(RideRepository.class);
        DriverLocationRepository locRepo = mock(DriverLocationRepository.class);

        User rider = makeRider(1L, "Rider");
        User staleDriver = makeDriver(10L, "Stale", true);
        User futureDriver = makeDriver(11L, "Future", true);
        User missingGpsDriver = makeDriver(12L, "Missing", true);
        User freshDriver = makeDriver(13L, "Fresh", true);

        LocalDateTime now = LocalDateTime.now();
        when(userRepo.findByRoleAndAvailableOrderByIdAsc(User.Role.DRIVER, true))
                .thenReturn(List.of(staleDriver, futureDriver, missingGpsDriver, freshDriver));
        when(rideRepo.findBusyDriverIds(anyCollection(), anyList())).thenReturn(List.of());
        List<DriverLocation> allLocations = List.of(
                makeLocation(staleDriver, 12.9716, 77.5946, now.minusSeconds(121)),
                makeLocation(futureDriver, 12.9716, 77.5946, now.plusSeconds(10)),
                makeLocation(freshDriver, 12.9800, 77.6000, now.minusSeconds(115))
        );
        when(locRepo.findByDriverIdIn(anyCollection())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Collection<Long> ids = (Collection<Long>) inv.getArgument(0);
            return allLocations.stream()
                    .filter(dl -> ids.contains(dl.getDriver().getId()))
                    .toList();
        });

        Ride validRide = makeRide(200L, rider, null, Ride.RideStatus.REQUESTED,
                12.9716, 77.5946, now.minusSeconds(5));
        when(rideRepo.findByIdForUpdate(200L)).thenReturn(Optional.of(validRide));
        when(userRepo.findByIdForUpdate(13L)).thenReturn(Optional.of(freshDriver));
        when(rideRepo.existsByDriverIdAndStatusIn(eq(13L), anyList())).thenReturn(false);
        when(rideRepo.save(any(Ride.class))).thenAnswer(inv -> inv.getArgument(0));

        DriverAssignmentService service = new DriverAssignmentService(userRepo, rideRepo, locRepo);

        User assigned = service.assignDriver(validRide);
        assertNotNull(assigned);
        assertEquals(13L, assigned.getId());

        // Partial coordinates must NOT fall back to legacy assignment
        Ride partialRide = makeRide(201L, rider, null, Ride.RideStatus.REQUESTED,
                12.9716, null, now);
        assertNull(service.assignDriver(partialRide));

        // Legacy ride (both null) still assigns first free online driver
        Ride legacyRide = makeRide(202L, rider, null, Ride.RideStatus.REQUESTED,
                null, null, now);
        when(rideRepo.findByIdForUpdate(202L)).thenReturn(Optional.of(legacyRide));
        when(userRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(staleDriver));
        when(rideRepo.existsByDriverIdAndStatusIn(eq(10L), anyList())).thenReturn(false);

        User legacyAssigned = service.assignDriver(legacyRide);
        assertNotNull(legacyAssigned);
        assertEquals(10L, legacyAssigned.getId());
    }

    // -------------------------------------------------------------------------
    // 3. Concurrency scenario 1: Simultaneous booking and pending dispatch
    // -------------------------------------------------------------------------

    @Test
    void concurrentBookingAndPendingDispatch_noDeadlockNoDuplicateNoDoubleRide() throws Exception {
        InMemoryLockingHarness harness = new InMemoryLockingHarness();
        User rider1 = makeRider(1L, "Rider1");
        User rider2 = makeRider(2L, "Rider2");
        User driver1 = makeDriver(10L, "Driver1", false);
        harness.users.put(1L, rider1);
        harness.users.put(2L, rider2);
        harness.users.put(10L, driver1);

        LocalDateTime now = LocalDateTime.now();
        harness.locations.put(10L, makeLocation(driver1, 12.9716, 77.5946, now.minusSeconds(5)));

        // Existing older pending ride R1
        Ride pendingR1 = makeRide(100L, rider1, null, Ride.RideStatus.REQUESTED,
                12.9716, 77.5946, now.minusSeconds(30));
        harness.rides.put(100L, pendingR1);

        DriverAssignmentService assignmentService = new DriverAssignmentService(
                harness.userRepository, harness.rideRepository, harness.locationRepository, harness.transactionTemplate);
        DriverController driverController = new DriverController(
                harness.userRepository, harness.rideRepository, assignmentService, harness.transactionTemplate);
        RideController rideController = new RideController(
                harness.rideRepository, harness.userRepository, new FareService(), assignmentService, harness.transactionTemplate);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        Future<ResponseEntity<?>> onlineFuture = pool.submit(() -> {
            ready.countDown();
            assertTrue(start.await(5, TimeUnit.SECONDS));
            return driverController.updateAvailability(10L, Map.of("available", true), jwtFor(10L, "DRIVER"));
        });

        Future<ResponseEntity<?>> bookFuture = pool.submit(() -> {
            ready.countDown();
            assertTrue(start.await(5, TimeUnit.SECONDS));
            return rideController.bookRide(jwtFor(2L, "RIDER"), Map.of(
                    "riderId", 2L,
                    "pickupLocation", "A",
                    "dropLocation", "B",
                    "distanceKm", 5.0,
                    "pickupLatitude", 12.9720,
                    "pickupLongitude", 77.5950
            ));
        });

        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();

        ResponseEntity<?> onlineResp = onlineFuture.get(10, TimeUnit.SECONDS);
        ResponseEntity<?> bookResp = bookFuture.get(10, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertEquals(HttpStatus.OK, onlineResp.getStatusCode());
        assertEquals(HttpStatus.CREATED, bookResp.getStatusCode());
        assertEquals(0, harness.lockOrderViolations.get());

        // Driver 10 must have AT MOST 1 active ride
        long activeCountForDriver10 = harness.rides.values().stream()
                .filter(r -> r.getDriver() != null && r.getDriver().getId().equals(10L)
                        && (r.getStatus() == Ride.RideStatus.ACCEPTED || r.getStatus() == Ride.RideStatus.ONGOING))
                .count();
        assertEquals(1L, activeCountForDriver10);
    }

    // -------------------------------------------------------------------------
    // 4. Concurrency scenario 2: Simultaneous ride completion and booking
    // -------------------------------------------------------------------------

    @Test
    void concurrentRideCompletionAndBooking_commitsCompletionBeforeDispatch_andNeverDoubleAssigns() throws Exception {
        InMemoryLockingHarness harness = new InMemoryLockingHarness();
        User rider1 = makeRider(1L, "Rider1");
        User rider2 = makeRider(2L, "Rider2");
        User rider3 = makeRider(3L, "Rider3");
        User driver1 = makeDriver(10L, "Driver1", true);
        harness.users.put(1L, rider1);
        harness.users.put(2L, rider2);
        harness.users.put(3L, rider3);
        harness.users.put(10L, driver1);

        LocalDateTime now = LocalDateTime.now();
        harness.locations.put(10L, makeLocation(driver1, 12.9716, 77.5946, now.minusSeconds(5)));

        // Ongoing ride for Driver 10 and an existing waiting ride
        Ride ongoingRide = makeRide(50L, rider1, driver1, Ride.RideStatus.ONGOING,
                12.9716, 77.5946, now.minusMinutes(5));
        Ride waitingRide = makeRide(60L, rider2, null, Ride.RideStatus.REQUESTED,
                12.9718, 77.5948, now.minusMinutes(1));
        harness.rides.put(50L, ongoingRide);
        harness.rides.put(60L, waitingRide);

        DriverAssignmentService assignmentService = new DriverAssignmentService(
                harness.userRepository, harness.rideRepository, harness.locationRepository, harness.transactionTemplate);
        RideController rideController = new RideController(
                harness.rideRepository, harness.userRepository, new FareService(), assignmentService, harness.transactionTemplate);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        Future<ResponseEntity<?>> completeFuture = pool.submit(() -> {
            ready.countDown();
            assertTrue(start.await(5, TimeUnit.SECONDS));
            return rideController.updateRideStatus(
                    jwtFor(10L, "DRIVER"), 50L, 10L, Map.of("status", "COMPLETED"));
        });

        Future<ResponseEntity<?>> bookFuture = pool.submit(() -> {
            ready.countDown();
            assertTrue(start.await(5, TimeUnit.SECONDS));
            return rideController.bookRide(jwtFor(3L, "RIDER"), Map.of(
                    "riderId", 3L,
                    "pickupLocation", "MG Road",
                    "dropLocation", "Indiranagar",
                    "distanceKm", 4.0,
                    "pickupLatitude", 12.9730,
                    "pickupLongitude", 77.5960
            ));
        });

        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();

        ResponseEntity<?> completeResp = completeFuture.get(10, TimeUnit.SECONDS);
        ResponseEntity<?> bookResp = bookFuture.get(10, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertEquals(HttpStatus.OK, completeResp.getStatusCode());
        assertEquals(HttpStatus.CREATED, bookResp.getStatusCode());
        assertEquals(0, harness.lockOrderViolations.get());
        assertEquals(Ride.RideStatus.COMPLETED, harness.rides.get(50L).getStatus());

        // Driver 10 can only hold ONE active ride after completion
        long activeCount = harness.rides.values().stream()
                .filter(r -> r.getDriver() != null && r.getDriver().getId().equals(10L)
                        && (r.getStatus() == Ride.RideStatus.ACCEPTED || r.getStatus() == Ride.RideStatus.ONGOING))
                .count();
        assertEquals(1L, activeCount);
    }

    // -------------------------------------------------------------------------
    // 5. Concurrency scenario 3 & 5: Multiple drivers dispatching + FIFO ordering
    // -------------------------------------------------------------------------

    @Test
    void multipleDriversDispatchingConcurrently_preservesFifoAndAssignsEachRideOnce() throws Exception {
        InMemoryLockingHarness harness = new InMemoryLockingHarness();
        User rider = makeRider(1L, "Rider1");
        User driver1 = makeDriver(10L, "Driver1", true);
        User driver2 = makeDriver(20L, "Driver2", true);
        User driver3 = makeDriver(30L, "Driver3", true);
        harness.users.put(1L, rider);
        harness.users.put(10L, driver1);
        harness.users.put(20L, driver2);
        harness.users.put(30L, driver3);

        LocalDateTime now = LocalDateTime.now();
        harness.locations.put(10L, makeLocation(driver1, 12.9716, 77.5946, now.minusSeconds(5)));
        harness.locations.put(20L, makeLocation(driver2, 12.9720, 77.5950, now.minusSeconds(5)));
        harness.locations.put(30L, makeLocation(driver3, 12.9725, 77.5955, now.minusSeconds(5)));

        // Three pending rides in strict FIFO order: R1 (t-30s, id 101), R2 (t-30s, id 102), R3 (t-10s, id 103)
        LocalDateTime tieTime = now.minusSeconds(30);
        Ride r1 = makeRide(101L, rider, null, Ride.RideStatus.REQUESTED, 12.9716, 77.5946, tieTime);
        Ride r2 = makeRide(102L, rider, null, Ride.RideStatus.REQUESTED, 12.9716, 77.5946, tieTime);
        Ride r3 = makeRide(103L, rider, null, Ride.RideStatus.REQUESTED, 12.9716, 77.5946, now.minusSeconds(10));
        harness.rides.put(101L, r1);
        harness.rides.put(102L, r2);
        harness.rides.put(103L, r3);

        DriverAssignmentService assignmentService = new DriverAssignmentService(
                harness.userRepository, harness.rideRepository, harness.locationRepository, harness.transactionTemplate);

        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch ready = new CountDownLatch(3);
        CountDownLatch start = new CountDownLatch(1);

        List<Future<Ride>> futures = new ArrayList<>();
        for (Long driverId : List.of(10L, 20L, 30L)) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return assignmentService.assignOldestPendingRide(driverId);
            }));
        }

        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();

        List<Long> assignedRideIds = new ArrayList<>();
        for (Future<Ride> f : futures) {
            Ride assigned = f.get(10, TimeUnit.SECONDS);
            if (assigned != null) {
                assignedRideIds.add(assigned.getId());
            }
        }
        pool.shutdownNow();

        assertEquals(0, harness.lockOrderViolations.get());
        // All 3 rides must be assigned to 3 distinct drivers (each ride once, each driver once)
        assertEquals(3, assignedRideIds.size());
        assertEquals(Set.of(101L, 102L, 103L), new HashSet<>(assignedRideIds));

        Set<Long> assignedDriverIds = new HashSet<>();
        for (Long rideId : List.of(101L, 102L, 103L)) {
            Ride stored = harness.rides.get(rideId);
            assertEquals(Ride.RideStatus.ACCEPTED, stored.getStatus());
            assertNotNull(stored.getDriver());
            assertTrue(assignedDriverIds.add(stored.getDriver().getId()),
                    "Driver assigned more than one active ride");
        }
    }

    @Test
    void singlePendingRide_dispatchedByMultipleDrivers_assignedExactlyOnceToNearest() throws Exception {
        InMemoryLockingHarness harness = new InMemoryLockingHarness();
        User rider = makeRider(1L, "Rider1");
        User dFar = makeDriver(10L, "Far", true);
        User dNear = makeDriver(20L, "Near", true);
        User dMid = makeDriver(30L, "Mid", true);
        harness.users.put(1L, rider);
        harness.users.put(10L, dFar);
        harness.users.put(20L, dNear);
        harness.users.put(30L, dMid);

        LocalDateTime now = LocalDateTime.now();
        harness.locations.put(10L, makeLocation(dFar, 13.1000, 77.7000, now.minusSeconds(5)));
        harness.locations.put(20L, makeLocation(dNear, 12.9717, 77.5947, now.minusSeconds(5)));
        harness.locations.put(30L, makeLocation(dMid, 12.9900, 77.6100, now.minusSeconds(5)));

        Ride oldest = makeRide(101L, rider, null, Ride.RideStatus.REQUESTED,
                12.9716, 77.5946, now.minusSeconds(60));
        Ride newer = makeRide(102L, rider, null, Ride.RideStatus.REQUESTED,
                12.9716, 77.5946, now.minusSeconds(10));
        harness.rides.put(101L, oldest);
        harness.rides.put(102L, newer);

        DriverAssignmentService assignmentService = new DriverAssignmentService(
                harness.userRepository, harness.rideRepository, harness.locationRepository, harness.transactionTemplate);

        // Single call assigns oldest (101) to nearest driver (20), leaving newer (102) waiting
        Ride assigned = assignmentService.assignOldestPendingRide(10L);
        assertNotNull(assigned);
        assertEquals(101L, assigned.getId());
        assertEquals(20L, assigned.getDriver().getId());
        assertEquals(Ride.RideStatus.REQUESTED, harness.rides.get(102L).getStatus());
    }

    // -------------------------------------------------------------------------
    // 6. Concurrency scenario 4: One driver must never receive two active rides
    // -------------------------------------------------------------------------

    @Test
    void concurrentBookingsForSingleDriver_assignsAtMostOneActiveRide() throws Exception {
        InMemoryLockingHarness harness = new InMemoryLockingHarness();
        User rider1 = makeRider(1L, "Rider1");
        User rider2 = makeRider(2L, "Rider2");
        User rider3 = makeRider(3L, "Rider3");
        User soleDriver = makeDriver(10L, "SoleDriver", true);
        harness.users.put(1L, rider1);
        harness.users.put(2L, rider2);
        harness.users.put(3L, rider3);
        harness.users.put(10L, soleDriver);

        LocalDateTime now = LocalDateTime.now();
        harness.locations.put(10L, makeLocation(soleDriver, 12.9716, 77.5946, now.minusSeconds(5)));

        DriverAssignmentService assignmentService = new DriverAssignmentService(
                harness.userRepository, harness.rideRepository, harness.locationRepository, harness.transactionTemplate);
        RideController rideController = new RideController(
                harness.rideRepository, harness.userRepository, new FareService(), assignmentService, harness.transactionTemplate);

        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch ready = new CountDownLatch(3);
        CountDownLatch start = new CountDownLatch(1);

        List<Future<ResponseEntity<?>>> futures = new ArrayList<>();
        for (Long riderId : List.of(1L, 2L, 3L)) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return rideController.bookRide(jwtFor(riderId, "RIDER"), Map.of(
                        "riderId", riderId,
                        "pickupLocation", "Pickup",
                        "dropLocation", "Drop",
                        "distanceKm", 3.0,
                        "pickupLatitude", 12.9716,
                        "pickupLongitude", 77.5946
                ));
            }));
        }

        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();

        for (Future<ResponseEntity<?>> f : futures) {
            ResponseEntity<?> resp = f.get(10, TimeUnit.SECONDS);
            assertEquals(HttpStatus.CREATED, resp.getStatusCode());
        }
        pool.shutdownNow();

        assertEquals(0, harness.lockOrderViolations.get());

        long acceptedCount = harness.rides.values().stream()
                .filter(r -> r.getStatus() == Ride.RideStatus.ACCEPTED)
                .count();
        long requestedCount = harness.rides.values().stream()
                .filter(r -> r.getStatus() == Ride.RideStatus.REQUESTED)
                .count();

        assertEquals(1L, acceptedCount, "Sole driver must accept exactly one ride");
        assertEquals(2L, requestedCount, "Other two rides must remain REQUESTED");
    }
}
