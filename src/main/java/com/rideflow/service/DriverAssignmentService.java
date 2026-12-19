
package com.rideflow.service;

import com.rideflow.entity.DriverLocation;
import com.rideflow.entity.Ride;
import com.rideflow.entity.User;
import com.rideflow.repository.DriverLocationRepository;
import com.rideflow.repository.RideRepository;
import com.rideflow.repository.UserRepository;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Service
public class DriverAssignmentService {

    public static final double EARTH_RADIUS_KM = 6371.0;
    public static final long MAX_LOCATION_AGE_SECONDS = 120; // 2 minutes

    private static final List<Ride.RideStatus> ACTIVE_STATUSES =
            List.of(
                    Ride.RideStatus.ACCEPTED,
                    Ride.RideStatus.ONGOING
            );

    private final UserRepository userRepository;
    private final RideRepository rideRepository;
    private final DriverLocationRepository locationRepository;
    private final TransactionTemplate transactionTemplate;
    private final NotificationService notificationService;

    @Autowired
    public DriverAssignmentService(
            UserRepository userRepository,
            RideRepository rideRepository,
            DriverLocationRepository locationRepository,
            TransactionTemplate transactionTemplate,
            NotificationService notificationService
    ) {
        this.userRepository = userRepository;
        this.rideRepository = rideRepository;
        this.locationRepository = locationRepository;
        this.transactionTemplate = transactionTemplate;
        this.notificationService = notificationService;
    }

    public DriverAssignmentService(
            UserRepository userRepository,
            RideRepository rideRepository,
            DriverLocationRepository locationRepository,
            TransactionTemplate transactionTemplate
    ) {
        this(userRepository, rideRepository, locationRepository, transactionTemplate, null);
    }

    public DriverAssignmentService(
            UserRepository userRepository,
            RideRepository rideRepository,
            DriverLocationRepository locationRepository
    ) {
        this(userRepository, rideRepository, locationRepository, null, null);
    }

    public static double calculateHaversineDistanceKm(
            double lat1, double lon1,
            double lat2, double lon2) {

        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);

        double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2.0) * Math.sin(dLon / 2.0);

        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));

        return EARTH_RADIUS_KM * c;
    }

    /**
     * Returns true only when the GPS record is non-null, has valid coordinates,
     * and its timestamp falls in the window (now - 120 s, now].
     * Future timestamps (clock skew / bad client) are explicitly rejected.
     */
    private boolean isLocationFreshAndValid(DriverLocation location, LocalDateTime now) {
        if (location == null) {
            return false;
        }

        Double lat = location.getLatitude();
        Double lon = location.getLongitude();
        LocalDateTime updatedAt = location.getUpdatedAt();

        if (lat == null || lon == null || updatedAt == null) {
            return false;
        }

        if (!Double.isFinite(lat) || !Double.isFinite(lon)
                || lat < -90.0 || lat > 90.0
                || lon < -180.0 || lon > 180.0) {
            return false;
        }

        // Reject future timestamps (e.g. clock-skewed GPS clients).
        if (updatedAt.isAfter(now)) {
            return false;
        }

        LocalDateTime cutoff = now.minusSeconds(MAX_LOCATION_AGE_SECONDS);
        return !updatedAt.isBefore(cutoff);
    }

    /**
     * Three-state coordinate classification for a ride's pickup location:
     * <ul>
     *   <li>BOTH_NULL  – legacy ride; use fallback assignment.</li>
     *   <li>VALID      – both fields present and within legal geographic range.</li>
     *   <li>INVALID    – only one field present, or values are out of range / non-finite.
     *                    Do NOT assign any driver.</li>
     * </ul>
     */
    private enum CoordState { BOTH_NULL, VALID, INVALID }

    private CoordState classifyPickupCoords(Double lat, Double lon) {
        boolean latNull = lat == null;
        boolean lonNull = lon == null;

        if (latNull && lonNull) {
            return CoordState.BOTH_NULL;
        }

        // One present, one missing → corrupted booking data.
        if (latNull || lonNull) {
            return CoordState.INVALID;
        }

        if (!Double.isFinite(lat) || !Double.isFinite(lon)
                || lat < -90.0 || lat > 90.0
                || lon < -180.0 || lon > 180.0) {
            return CoordState.INVALID;
        }

        return CoordState.VALID;
    }

    private <T> T executeInTransaction(Supplier<T> action) {
        if (transactionTemplate != null) {
            return transactionTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    private record DriverDistance(Long driverId, double distanceKm) {}

    private enum AttemptOutcome {
        ASSIGNED,
        RIDE_UNAVAILABLE,
        DRIVER_UNAVAILABLE,
        INVALID_RIDE
    }

    private record AttemptResult(AttemptOutcome outcome, Ride ride, User driver) {
        static AttemptResult assigned(Ride ride, User driver) {
            return new AttemptResult(AttemptOutcome.ASSIGNED, ride, driver);
        }

        static AttemptResult rideUnavailable(Ride ride) {
            return new AttemptResult(AttemptOutcome.RIDE_UNAVAILABLE, ride, null);
        }

        static AttemptResult driverUnavailable() {
            return new AttemptResult(AttemptOutcome.DRIVER_UNAVAILABLE, null, null);
        }

        static AttemptResult invalidRide() {
            return new AttemptResult(AttemptOutcome.INVALID_RIDE, null, null);
        }
    }

    /**
     * Performs a non-locking read to rank eligible free online drivers for a ride.
     * For {@link CoordState#VALID}, drivers with fresh GPS (within 120s) are
     * ordered by Haversine distance ascending (tie-breaking by driver ID).
     * For {@link CoordState#BOTH_NULL}, free online drivers are returned in ascending ID order.
     */
    private List<Long> findEligibleCandidateDriverIds(
            CoordState coordState,
            Double pickupLat,
            Double pickupLon) {

        if (coordState == CoordState.INVALID) {
            return List.of();
        }

        List<User> onlineDrivers =
                userRepository.findByRoleAndAvailableOrderByIdAsc(User.Role.DRIVER, true);

        if (onlineDrivers.isEmpty()) {
            return List.of();
        }

        List<Long> onlineDriverIds = onlineDrivers.stream()
                .map(User::getId)
                .toList();

        Set<Long> busyDriverIds = new HashSet<>(
                rideRepository.findBusyDriverIds(onlineDriverIds, ACTIVE_STATUSES)
        );

        List<User> eligibleDrivers = onlineDrivers.stream()
                .filter(driver -> driver.isAvailable() && !busyDriverIds.contains(driver.getId()))
                .toList();

        if (eligibleDrivers.isEmpty()) {
            return List.of();
        }

        if (coordState == CoordState.BOTH_NULL) {
            return eligibleDrivers.stream()
                    .map(User::getId)
                    .toList();
        }

        List<Long> eligibleIds = eligibleDrivers.stream()
                .map(User::getId)
                .toList();

        // The DB unique constraint on driver_id guarantees at most one row per driver.
        Map<Long, DriverLocation> locations = locationRepository
                .findByDriverIdIn(eligibleIds)
                .stream()
                .collect(Collectors.toMap(
                        dl -> dl.getDriver().getId(),
                        dl -> dl,
                        (existing, replacement) -> existing
                ));

        LocalDateTime now = LocalDateTime.now();
        List<DriverDistance> ranked = new ArrayList<>();

        for (User driver : eligibleDrivers) {
            DriverLocation location = locations.get(driver.getId());
            if (isLocationFreshAndValid(location, now)) {
                double distance = calculateHaversineDistanceKm(
                        pickupLat,
                        pickupLon,
                        location.getLatitude(),
                        location.getLongitude()
                );
                ranked.add(new DriverDistance(driver.getId(), distance));
            }
        }

        ranked.sort(Comparator.comparingDouble(DriverDistance::distanceKm)
                .thenComparingLong(DriverDistance::driverId));

        return ranked.stream()
                .map(DriverDistance::driverId)
                .toList();
    }

    /**
     * Atomically locks one pending ride and one candidate driver in global order:
     * {@code rides(rideId) -> users(driverId)}.
     *
     * <p>Because both {@code PESSIMISTIC_WRITE} locks are acquired before the first
     * non-locking read ({@code existsByDriverIdAndStatusIn}), InnoDB {@code REPEATABLE_READ}
     * establishes its read snapshot strictly after any previous holder of the driver lock
     * has committed, preventing duplicate active ride assignments.
     */
    private AttemptResult tryAssignRideToDriver(
            Long rideId,
            Long driverId,
            boolean requireFreshLocation) {

        return executeInTransaction(() -> {
            Ride lockedRide = rideRepository.findByIdForUpdate(rideId).orElse(null);

            if (lockedRide == null
                    || lockedRide.getStatus() != Ride.RideStatus.REQUESTED
                    || lockedRide.getDriver() != null
                    || !lockedRide.isEligibleForDispatch(LocalDateTime.now())) {
                return AttemptResult.rideUnavailable(lockedRide);
            }

            CoordState coordState = classifyPickupCoords(
                    lockedRide.getPickupLatitude(),
                    lockedRide.getPickupLongitude()
            );

            if (coordState == CoordState.INVALID) {
                return AttemptResult.invalidRide();
            }

            User lockedDriver = userRepository.findByIdForUpdate(driverId).orElse(null);

            if (lockedDriver == null
                    || lockedDriver.getRole() != User.Role.DRIVER
                    || !lockedDriver.isAvailable()) {
                return AttemptResult.driverUnavailable();
            }

            boolean busy = rideRepository.existsByDriverIdAndStatusIn(
                    driverId,
                    ACTIVE_STATUSES
            );

            if (busy) {
                return AttemptResult.driverUnavailable();
            }

            if (requireFreshLocation && coordState == CoordState.VALID) {
                List<DriverLocation> driverLocations =
                        locationRepository.findByDriverIdIn(List.of(driverId));
                DriverLocation location = driverLocations.isEmpty() ? null : driverLocations.get(0);
                if (!isLocationFreshAndValid(location, LocalDateTime.now())) {
                    return AttemptResult.driverUnavailable();
                }
            }

            lockedRide.setDriver(lockedDriver);
            lockedRide.setStatus(Ride.RideStatus.ACCEPTED);

            Ride savedRide = rideRepository.save(lockedRide);
            return AttemptResult.assigned(savedRide, lockedDriver);
        });
    }

    private boolean isStillPending(Long rideId) {
        Ride ride = rideRepository.findById(rideId).orElse(null);
        return ride != null
                && ride.getStatus() == Ride.RideStatus.REQUESTED
                && ride.getDriver() == null;
    }

    private User assignSingleRideFromCandidates(Ride ride, boolean returnConcurrentlyAssigned) {
        CoordState coordState = classifyPickupCoords(
                ride.getPickupLatitude(),
                ride.getPickupLongitude()
        );

        // Corrupted / partial coordinates → refuse to assign any driver.
        if (coordState == CoordState.INVALID) {
            return null;
        }

        List<Long> candidates = findEligibleCandidateDriverIds(
                coordState,
                ride.getPickupLatitude(),
                ride.getPickupLongitude()
        );

        for (Long candidateId : candidates) {
            AttemptResult result = tryAssignRideToDriver(
                    ride.getId(),
                    candidateId,
                    coordState == CoordState.VALID
            );

            if (result.outcome() == AttemptOutcome.ASSIGNED) {
                ride.setDriver(result.driver());
                ride.setStatus(result.ride().getStatus());
                if (notificationService != null) {
                    notificationService.notifyDriverAssigned(result.ride(), result.driver());
                }
                return result.driver();
            }

            if (result.outcome() == AttemptOutcome.RIDE_UNAVAILABLE) {
                if (returnConcurrentlyAssigned) {
                    Ride current = result.ride();
                    if (current != null
                            && current.getDriver() != null
                            && current.getStatus() == Ride.RideStatus.ACCEPTED) {
                        ride.setDriver(current.getDriver());
                        ride.setStatus(current.getStatus());
                        return current.getDriver();
                    }
                }
                return null;
            }

            if (result.outcome() == AttemptOutcome.INVALID_RIDE) {
                return null;
            }
        }

        if (returnConcurrentlyAssigned) {
            Ride latest = rideRepository.findById(ride.getId()).orElse(null);
            if (latest != null
                    && latest.getDriver() != null
                    && latest.getStatus() == Ride.RideStatus.ACCEPTED) {
                ride.setDriver(latest.getDriver());
                ride.setStatus(latest.getStatus());
                return latest.getDriver();
            }
        }

        return null;
    }

    /**
     * Immediately attempts to assign the best eligible driver to a newly booked ride.
     * Future scheduled rides are never assigned here.
     *
     * <p>Each candidate attempt executes in its own short transaction acquiring only two
     * single-row locks in global order {@code rides(rideId) -> users(driverId)}, avoiding
     * bulk table/range locks and lock-order inversions.
     *
     * @param ride the persisted (or transient) {@link Ride} to assign.
     * @return the assigned {@link User} driver if assigned (or already concurrently assigned),
     *         otherwise {@code null}.
     */
    public User assignDriver(Ride ride) {
        if (ride == null) {
            return null;
        }

        if (!ride.isEligibleForDispatch(LocalDateTime.now())) {
            return null;
        }

        if (ride.getId() == null) {
            final Ride toSave = ride;
            ride = executeInTransaction(() -> rideRepository.save(toSave));
        }

        return assignSingleRideFromCandidates(ride, true);
    }

    /**
     * Periodically dispatches scheduled rides whose scheduled pickup time has become eligible,
     * reusing nearest-driver Haversine selection and {@code rides(id) -> users(id)} locking.
     *
     * @return list of scheduled rides assigned in this pass.
     */
    @Scheduled(fixedDelayString = "${rideflow.scheduling.dispatch-interval-ms:15000}")
    public List<Ride> dispatchDueScheduledRides() {
        List<Ride> dueRides = rideRepository.findDueScheduledRides(
                Ride.RideStatus.REQUESTED,
                LocalDateTime.now()
        );

        if (dueRides.isEmpty()) {
            return List.of();
        }

        List<Ride> assigned = new ArrayList<>();
        for (Ride dueRide : dueRides) {
            if (!dueRide.isEligibleForDispatch(LocalDateTime.now())) {
                continue;
            }
            User driver = assignSingleRideFromCandidates(dueRide, false);
            if (driver != null) {
                if (notificationService != null) {
                    notificationService.notifyScheduledRideEligibleForRider(dueRide);
                    notificationService.notifyScheduledRideEligibleForDriver(dueRide, driver.getId());
                }
                assigned.add(dueRide);
            } else if (notificationService != null && isStillPending(dueRide.getId())) {
                notificationService.notifyScheduledRideEligibleForRider(dueRide);
                List<User> onlineDrivers =
                        userRepository.findByRoleAndAvailableOrderByIdAsc(User.Role.DRIVER, true);
                for (User onlineDriver : onlineDrivers) {
                    notificationService.notifyScheduledRideEligibleForDriver(
                            dueRide,
                            onlineDriver.getId()
                    );
                }
            }
        }
        return assigned;
    }

    /**
     * Assigns the oldest unassigned REQUESTED ride (ordered by {@code createdAt ASC, id ASC})
     * to the most appropriate eligible online driver (proximity-aware for rides with coordinates;
     * triggering-driver fallback for legacy rides without coordinates).
     *
     * <p><b>Lock ordering</b> (consistent with {@link #assignDriver} and {@code acceptRide}):
     * <ol>
     *   <li>Read pending rides in FIFO order without locking.</li>
     *   <li>For each candidate attempt, acquire {@code PESSIMISTIC_WRITE} on the single
     *       pending ride row ({@code rides(rideId)}), then on the single candidate driver
     *       row ({@code users(driverId)}).</li>
     * </ol>
     * If another concurrent dispatcher claims the head ride first, this method advances
     * to the next oldest pending ride in FIFO order.
     *
     * @param driverId ID of the driver who just became free (newly online,
     *                 completed a ride, or cancelled an accepted ride).
     * @return the saved {@link Ride} if one was assigned, otherwise {@code null}.
     */
    public Ride assignOldestPendingRide(Long driverId) {
        if (driverId == null) {
            return null;
        }

        User triggeringDriver = userRepository.findById(driverId).orElse(null);
        if (triggeringDriver == null
                || triggeringDriver.getRole() != User.Role.DRIVER
                || !triggeringDriver.isAvailable()) {
            return null;
        }

        if (rideRepository.existsByDriverIdAndStatusIn(driverId, ACTIVE_STATUSES)) {
            return null;
        }

        List<Ride> pendingRides =
                rideRepository.findEligiblePendingRides(
                        Ride.RideStatus.REQUESTED,
                        LocalDateTime.now()
                );

        if (pendingRides.isEmpty()) {
            return null;
        }

        for (Ride pendingRide : pendingRides) {
            CoordState coordState = classifyPickupCoords(
                    pendingRide.getPickupLatitude(),
                    pendingRide.getPickupLongitude()
            );

            if (coordState == CoordState.INVALID) {
                if (isStillPending(pendingRide.getId())) {
                    return null;
                }
                continue;
            }

            List<Long> candidates;
            if (coordState == CoordState.BOTH_NULL) {
                // Legacy ride without coordinates: assign the triggering driver directly.
                candidates = List.of(driverId);
            } else {
                candidates = findEligibleCandidateDriverIds(
                        coordState,
                        pendingRide.getPickupLatitude(),
                        pendingRide.getPickupLongitude()
                );

                if (candidates.isEmpty()) {
                    if (isStillPending(pendingRide.getId())) {
                        return null;
                    }
                    continue;
                }
            }

            boolean rideUnavailable = false;
            for (Long candidateId : candidates) {
                AttemptResult result = tryAssignRideToDriver(
                        pendingRide.getId(),
                        candidateId,
                        coordState == CoordState.VALID
                );

                if (result.outcome() == AttemptOutcome.ASSIGNED) {
                    if (notificationService != null) {
                        if (result.ride().isScheduled()) {
                            notificationService.notifyScheduledRideEligibleForRider(result.ride());
                            notificationService.notifyScheduledRideEligibleForDriver(
                                    result.ride(),
                                    result.driver().getId()
                            );
                        }
                        notificationService.notifyDriverAssigned(result.ride(), result.driver());
                    }
                    return result.ride();
                }

                if (result.outcome() == AttemptOutcome.RIDE_UNAVAILABLE) {
                    rideUnavailable = true;
                    break;
                }

                if (result.outcome() == AttemptOutcome.INVALID_RIDE) {
                    return null;
                }
            }

            if (rideUnavailable) {
                continue;
            }

            // Head-of-queue ride is still REQUESTED, but no candidate driver succeeded.
            return null;
        }

        return null;
    }
}
