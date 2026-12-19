package com.rideflow.service;

import com.rideflow.controller.NotificationController;
import com.rideflow.controller.RideController;
import com.rideflow.entity.DriverLocation;
import com.rideflow.entity.Notification;
import com.rideflow.entity.Notification.NotificationType;
import com.rideflow.entity.Ride;
import com.rideflow.entity.User;
import com.rideflow.repository.DriverLocationRepository;
import com.rideflow.repository.NotificationRepository;
import com.rideflow.repository.RideRepository;
import com.rideflow.repository.UserRepository;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NotificationServiceAndControllerTest {

    private static Jwt jwtFor(Long userId, String role) {
        return new Jwt(
                "token-" + userId,
                Instant.now(),
                Instant.now().plusSeconds(3600),
                Map.of("alg", "HS256"),
                Map.of("sub", String.valueOf(userId), "role", role)
        );
    }

    private static User makeUser(Long id, String name, User.Role role, boolean available) {
        User u = new User();
        u.setId(id);
        u.setName(name);
        u.setEmail(name.toLowerCase() + "@test.com");
        u.setPassword("secret");
        u.setRole(role);
        u.setAvailable(available);
        return u;
    }

    private static Ride makeRide(
            Long id,
            User rider,
            User driver,
            Ride.RideStatus status,
            boolean scheduled,
            LocalDateTime scheduledTime) {
        Ride r = new Ride();
        ReflectionTestUtils.setField(r, "id", id);
        r.setRider(rider);
        r.setDriver(driver);
        r.setPickupLocation("MG Road");
        r.setDropLocation("Indiranagar");
        r.setFare(180.0);
        r.setStatus(status);
        r.setScheduled(scheduled);
        r.setScheduledTime(scheduledTime);
        return r;
    }

    private static NotificationRepository inMemoryNotificationRepository(
            Map<Long, Notification> store,
            Set<String> dedupKeys,
            AtomicLong idSeq) {
        return (NotificationRepository) Proxy.newProxyInstance(
                NotificationRepository.class.getClassLoader(),
                new Class<?>[]{NotificationRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "existsByDedupKey" -> {
                        String key = (String) args[0];
                        yield key != null && dedupKeys.contains(key);
                    }
                    case "save", "saveAndFlush" -> {
                        Notification n = (Notification) args[0];
                        if (n.getId() == null) {
                            if (n.getDedupKey() != null && !dedupKeys.add(n.getDedupKey())) {
                                throw new DataIntegrityViolationException("Duplicate dedup_key: " + n.getDedupKey());
                            }
                            ReflectionTestUtils.setField(n, "id", idSeq.incrementAndGet());
                        }
                        store.put(n.getId(), n);
                        yield n;
                    }
                    case "findById" -> Optional.ofNullable(store.get((Long) args[0]));
                    case "findByRecipientIdOrderByCreatedAtDescIdDesc" -> {
                        Long recipientId = (Long) args[0];
                        yield store.values().stream()
                                .filter(n -> recipientId.equals(n.getRecipientId()))
                                .sorted(Comparator.comparing(Notification::getCreatedAt).reversed()
                                        .thenComparing(Comparator.comparingLong(Notification::getId).reversed()))
                                .toList();
                    }
                    case "countByRecipientIdAndReadFalse" -> {
                        Long recipientId = (Long) args[0];
                        yield store.values().stream()
                                .filter(n -> recipientId.equals(n.getRecipientId()) && !n.isRead())
                                .count();
                    }
                    case "markAllAsReadByRecipientId" -> {
                        Long recipientId = (Long) args[0];
                        int updated = 0;
                        for (Notification n : store.values()) {
                            if (recipientId.equals(n.getRecipientId()) && !n.isRead()) {
                                n.setRead(true);
                                updated++;
                            }
                        }
                        yield updated;
                    }
                    default -> throw new UnsupportedOperationException("NotificationRepository." + method.getName());
                });
    }

    @Test
    void notificationCrudUnreadCountAndOwnershipAuthorization() {
        ConcurrentHashMap<Long, Notification> store = new ConcurrentHashMap<>();
        Set<String> dedupKeys = ConcurrentHashMap.newKeySet();
        NotificationRepository repo = inMemoryNotificationRepository(store, dedupKeys, new AtomicLong(0));
        NotificationService service = new NotificationService(repo);
        NotificationController controller = new NotificationController(service);

        Notification n1 = service.createNotificationIfAbsent(
                1L, "Ride Booked", "Ride #10 booked.", NotificationType.RIDE_BOOKED, 10L, "k1");
        Notification n2 = service.createNotificationIfAbsent(
                1L, "Driver Assigned", "Driver assigned to Ride #10.", NotificationType.DRIVER_ASSIGNED, 10L, "k2");
        Notification otherUserNotif = service.createNotificationIfAbsent(
                2L, "Other Ride", "Belongs to user 2.", NotificationType.RIDE_BOOKED, 11L, "k3");

        assertNotNull(n1);
        assertFalse(n1.isRead());
        assertNotNull(n1.getCreatedAt());

        Jwt user1Jwt = jwtFor(1L, "RIDER");
        Jwt user2Jwt = jwtFor(2L, "RIDER");

        // Unauthenticated requests rejected
        assertEquals(HttpStatus.UNAUTHORIZED, controller.getMyNotifications(null).getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, controller.getUnreadCount(null).getStatusCode());

        // Fetch notifications returns only user 1's notifications
        ResponseEntity<?> listResp = controller.getMyNotifications(user1Jwt);
        assertEquals(HttpStatus.OK, listResp.getStatusCode());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) listResp.getBody();
        assertNotNull(list);
        assertEquals(2, list.size());
        assertTrue(list.stream().allMatch(item -> Long.valueOf(1L).equals(item.get("recipientId"))));

        // Unread count for user 1 is 2
        ResponseEntity<?> countResp = controller.getUnreadCount(user1Jwt);
        assertEquals(HttpStatus.OK, countResp.getStatusCode());
        assertEquals(2L, ((Map<?, ?>) Objects.requireNonNull(countResp.getBody())).get("unreadCount"));

        // User 1 cannot mark user 2's notification as read -> 403 Forbidden
        ResponseEntity<?> forbiddenResp = controller.markAsRead(otherUserNotif.getId(), user1Jwt);
        assertEquals(HttpStatus.FORBIDDEN, forbiddenResp.getStatusCode());
        assertFalse(store.get(otherUserNotif.getId()).isRead());

        // Missing notification -> 404 Not Found
        assertEquals(HttpStatus.NOT_FOUND, controller.markAsRead(9999L, user1Jwt).getStatusCode());

        // User 1 marks one notification as read -> unread count drops to 1
        ResponseEntity<?> readOneResp = controller.markAsRead(n1.getId(), user1Jwt);
        assertEquals(HttpStatus.OK, readOneResp.getStatusCode());
        assertTrue(store.get(n1.getId()).isRead());
        assertEquals(1L, service.getUnreadCount(1L));

        // User 1 marks all as read -> unread count drops to 0, user 2 unaffected
        ResponseEntity<?> readAllResp = controller.markAllAsRead(user1Jwt);
        assertEquals(HttpStatus.OK, readAllResp.getStatusCode());
        assertEquals(0L, service.getUnreadCount(1L));
        assertTrue(store.get(n2.getId()).isRead());
        assertEquals(1L, service.getUnreadCount(2L));
        assertEquals(1L, ((Map<?, ?>) Objects.requireNonNull(controller.getUnreadCount(user2Jwt).getBody())).get("unreadCount"));
    }

    @Test
    void rideLifecycleEvents_deliverExpectedRiderAndDriverNotifications() {
        ConcurrentHashMap<Long, Notification> store = new ConcurrentHashMap<>();
        Set<String> dedupKeys = ConcurrentHashMap.newKeySet();
        NotificationRepository notifRepo = inMemoryNotificationRepository(store, dedupKeys, new AtomicLong(0));
        NotificationService notificationService = new NotificationService(notifRepo);

        RideRepository rideRepo = mock(RideRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        DriverLocationRepository locRepo = mock(DriverLocationRepository.class);

        User rider = makeUser(1L, "Rider1", User.Role.RIDER, false);
        User driver = makeUser(10L, "Driver10", User.Role.DRIVER, true);
        LocalDateTime now = LocalDateTime.now();
        DriverLocation loc = new DriverLocation();
        loc.setDriver(driver);
        loc.setLatitude(12.9716);
        loc.setLongitude(77.5946);
        ReflectionTestUtils.setField(loc, "updatedAt", now.minusSeconds(5));

        Map<Long, Ride> rides = new ConcurrentHashMap<>();
        AtomicLong rideIdSeq = new AtomicLong(100);

        when(userRepo.findById(1L)).thenReturn(Optional.of(rider));
        when(userRepo.findById(10L)).thenReturn(Optional.of(driver));
        when(userRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(driver));
        when(userRepo.findByRoleAndAvailableOrderByIdAsc(User.Role.DRIVER, true)).thenReturn(List.of(driver));
        when(locRepo.findByDriverIdIn(anyCollection())).thenReturn(List.of(loc));
        when(rideRepo.findBusyDriverIds(anyCollection(), anyList())).thenReturn(List.of());
        when(rideRepo.existsByDriverIdAndStatusIn(eq(10L), anyList())).thenReturn(false);
        when(rideRepo.findById(anyLong())).thenAnswer(inv -> Optional.ofNullable(rides.get((Long) inv.getArgument(0))));
        when(rideRepo.findByIdForUpdate(anyLong())).thenAnswer(inv -> Optional.ofNullable(rides.get((Long) inv.getArgument(0))));
        when(rideRepo.save(any(Ride.class))).thenAnswer(inv -> {
            Ride r = inv.getArgument(0);
            if (r.getId() == null) {
                ReflectionTestUtils.setField(r, "id", rideIdSeq.incrementAndGet());
            }
            rides.put(r.getId(), r);
            return r;
        });
        when(rideRepo.assignDriverIfAvailable(
                anyLong(), eq(driver), eq(10L),
                eq(Ride.RideStatus.REQUESTED), eq(Ride.RideStatus.ACCEPTED), any(LocalDateTime.class)))
                .thenAnswer(inv -> {
                    Ride r = rides.get((Long) inv.getArgument(0));
                    if (r != null && r.getStatus() == Ride.RideStatus.REQUESTED && r.getDriver() == null) {
                        r.setDriver(driver);
                        r.setStatus(Ride.RideStatus.ACCEPTED);
                        return 1;
                    }
                    return 0;
                });
        when(rideRepo.findEligiblePendingRides(eq(Ride.RideStatus.REQUESTED), any(LocalDateTime.class)))
                .thenReturn(List.of());

        DriverAssignmentService assignmentService = new DriverAssignmentService(
                userRepo, rideRepo, locRepo, null, notificationService);
        RideController controller = new RideController(
                rideRepo, userRepo, new FareService(), assignmentService, null, notificationService);

        // 1. Immediate booking -> RIDE_BOOKED + DRIVER_ASSIGNED (rider), RIDE_ASSIGNED (driver)
        ResponseEntity<?> bookResp = controller.bookRide(jwtFor(1L, "RIDER"), Map.of(
                "riderId", 1L,
                "pickupLocation", "MG Road",
                "dropLocation", "Indiranagar",
                "distanceKm", 4.0,
                "pickupLatitude", 12.9716,
                "pickupLongitude", 77.5946
        ));
        assertEquals(HttpStatus.CREATED, bookResp.getStatusCode());
        Long ride1Id = (Long) ((Map<?, ?>) Objects.requireNonNull(bookResp.getBody())).get("rideId");

        // 2. Start + complete ride1 -> RIDE_STARTED + RIDE_COMPLETED (rider)
        controller.updateRideStatus(jwtFor(10L, "DRIVER"), ride1Id, 10L, Map.of("status", "ONGOING"));
        controller.updateRideStatus(jwtFor(10L, "DRIVER"), ride1Id, 10L, Map.of("status", "COMPLETED"));

        // 3. Manual accept + rider cancel on ride2 -> RIDE_ACCEPTED (both), RIDE_CANCELLED (both)
        Ride ride2 = makeRide(200L, rider, null, Ride.RideStatus.REQUESTED, false, null);
        rides.put(200L, ride2);
        assertEquals(HttpStatus.OK, controller.acceptRide(jwtFor(10L, "DRIVER"), 200L, 10L).getStatusCode());
        assertEquals(HttpStatus.OK, controller.cancelRide(jwtFor(1L, "RIDER"), 200L, 1L).getStatusCode());

        List<NotificationType> riderTypes = store.values().stream()
                .filter(n -> n.getRecipientId().equals(1L))
                .map(Notification::getType)
                .toList();
        assertTrue(riderTypes.containsAll(List.of(
                NotificationType.RIDE_BOOKED,
                NotificationType.DRIVER_ASSIGNED,
                NotificationType.RIDE_STARTED,
                NotificationType.RIDE_COMPLETED,
                NotificationType.RIDE_ACCEPTED,
                NotificationType.RIDE_CANCELLED
        )));

        List<NotificationType> driverTypes = store.values().stream()
                .filter(n -> n.getRecipientId().equals(10L))
                .map(Notification::getType)
                .toList();
        assertTrue(driverTypes.containsAll(List.of(
                NotificationType.RIDE_ASSIGNED,
                NotificationType.RIDE_ACCEPTED,
                NotificationType.RIDE_CANCELLED
        )));
    }

    @Test
    void scheduledRideEligibleAndConcurrentDispatch_deduplicatesNotifications() throws Exception {
        ConcurrentHashMap<Long, Notification> store = new ConcurrentHashMap<>();
        Set<String> dedupKeys = ConcurrentHashMap.newKeySet();
        NotificationRepository notifRepo = inMemoryNotificationRepository(store, dedupKeys, new AtomicLong(0));
        NotificationService notificationService = new NotificationService(notifRepo);

        RideRepository rideRepo = mock(RideRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        DriverLocationRepository locRepo = mock(DriverLocationRepository.class);

        User rider = makeUser(1L, "Rider1", User.Role.RIDER, false);
        User driver = makeUser(10L, "Driver10", User.Role.DRIVER, true);
        LocalDateTime now = LocalDateTime.now();

        // Due scheduled ride with valid coords but NO fresh driver GPS yet -> stays REQUESTED
        Ride dueRide = makeRide(300L, rider, null, Ride.RideStatus.REQUESTED, true, now.minusSeconds(5));
        dueRide.setPickupLatitude(12.9716);
        dueRide.setPickupLongitude(77.5946);

        when(rideRepo.findDueScheduledRides(eq(Ride.RideStatus.REQUESTED), any(LocalDateTime.class)))
                .thenReturn(List.of(dueRide));
        when(rideRepo.findById(300L)).thenReturn(Optional.of(dueRide));
        when(userRepo.findByRoleAndAvailableOrderByIdAsc(User.Role.DRIVER, true))
                .thenReturn(List.of(driver));
        when(rideRepo.findBusyDriverIds(anyCollection(), anyList())).thenReturn(List.of());
        when(locRepo.findByDriverIdIn(anyCollection())).thenReturn(List.of());

        DriverAssignmentService assignmentService = new DriverAssignmentService(
                userRepo, rideRepo, locRepo, null, notificationService);

        // Concurrent scheduler invocations must emit at most ONE eligible notification per user
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch ready = new CountDownLatch(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                assignmentService.dispatchDueScheduledRides();
                return null;
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();
        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        long riderEligibleCount = store.values().stream()
                .filter(n -> n.getRecipientId().equals(1L)
                        && n.getType() == NotificationType.SCHEDULED_RIDE_ELIGIBLE)
                .count();
        long driverEligibleCount = store.values().stream()
                .filter(n -> n.getRecipientId().equals(10L)
                        && n.getType() == NotificationType.SCHEDULED_RIDE_ELIGIBLE)
                .count();

        assertEquals(1L, riderEligibleCount, "Rider must receive SCHEDULED_RIDE_ELIGIBLE exactly once");
        assertEquals(1L, driverEligibleCount, "Driver must receive SCHEDULED_RIDE_ELIGIBLE exactly once");
    }
}
