
package com.rideflow.repository;

import com.rideflow.entity.Ride;
import com.rideflow.entity.User;
import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface RideRepository extends JpaRepository<Ride, Long> {

    List<Ride> findByRiderId(Long riderId);

    List<Ride> findByDriverId(Long driverId);

    List<Ride> findByStatus(Ride.RideStatus status);

    long countByDriverId(Long driverId);

    long countByDriverIdAndStatus(
            Long driverId,
            Ride.RideStatus status
    );

    boolean existsByDriverIdAndStatusIn(
            Long driverId,
            List<Ride.RideStatus> statuses
    );

    @Query("SELECT DISTINCT r.driver.id FROM Ride r " +
           "WHERE r.driver.id IN :driverIds " +
           "AND r.status IN :statuses")
    List<Long> findBusyDriverIds(
            @Param("driverIds") Collection<Long> driverIds,
            @Param("statuses") List<Ride.RideStatus> statuses
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Ride r WHERE r.id = :rideId")
    Optional<Ride> findByIdForUpdate(@Param("rideId") Long rideId);

    List<Ride> findByStatusAndDriverIsNullOrderByCreatedAtAscIdAsc(
            Ride.RideStatus status
    );

    @Query("SELECT r FROM Ride r " +
           "WHERE r.status = :status " +
           "AND r.driver IS NULL " +
           "AND (r.scheduled IS NULL OR r.scheduled = false OR r.scheduledTime <= :eligibleBefore) " +
           "ORDER BY r.createdAt ASC, r.id ASC")
    List<Ride> findEligiblePendingRides(
            @Param("status") Ride.RideStatus status,
            @Param("eligibleBefore") LocalDateTime eligibleBefore
    );

    @Query("SELECT r FROM Ride r " +
           "WHERE r.status = :status " +
           "AND r.driver IS NULL " +
           "AND r.scheduled = true " +
           "AND r.scheduledTime IS NOT NULL " +
           "AND r.scheduledTime <= :now " +
           "ORDER BY r.scheduledTime ASC, r.createdAt ASC, r.id ASC")
    List<Ride> findDueScheduledRides(
            @Param("status") Ride.RideStatus status,
            @Param("now") LocalDateTime now
    );

    @Query("SELECT r FROM Ride r " +
           "WHERE r.status = :status " +
           "AND r.driver IS NULL " +
           "AND r.scheduled = true " +
           "AND r.scheduledTime IS NOT NULL " +
           "AND r.scheduledTime > :now " +
           "ORDER BY r.scheduledTime ASC, r.id ASC")
    List<Ride> findUpcomingScheduledRides(
            @Param("status") Ride.RideStatus status,
            @Param("now") LocalDateTime now
    );

    @Query("SELECT COALESCE(SUM(r.fare), 0) FROM Ride r " +
           "WHERE r.driver.id = :driverId " +
           "AND r.status = :status")
    Double calculateDriverEarnings(
            @Param("driverId") Long driverId,
            @Param("status") Ride.RideStatus status
    );

    @Modifying
    @Transactional
    @Query("UPDATE Ride r SET r.driver = :driver, " +
           "r.status = :acceptedStatus " +
           "WHERE r.id = :rideId " +
           "AND r.status = :requestedStatus " +
           "AND r.driver IS NULL " +
           "AND (r.scheduled IS NULL OR r.scheduled = false OR r.scheduledTime <= :now) " +
           "AND EXISTS (" +
           "SELECT u.id FROM User u " +
           "WHERE u.id = :driverId AND u.available = true)")
    int assignDriverIfAvailable(
            @Param("rideId") Long rideId,
            @Param("driver") User driver,
            @Param("driverId") Long driverId,
            @Param("requestedStatus") Ride.RideStatus requestedStatus,
            @Param("acceptedStatus") Ride.RideStatus acceptedStatus,
            @Param("now") LocalDateTime now
    );
}
