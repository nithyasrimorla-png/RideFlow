
package com.rideflow.entity;

import com.rideflow.service.FareService;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

@Entity
@Table(name = "rides")
public class Ride {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne
    @JoinColumn(name = "rider_id", nullable = false)
    private User rider;

    @ManyToOne
    @JoinColumn(name = "driver_id")
    private User driver;

    private String pickupLocation;

    private String dropLocation;

    @Column(name = "pickup_latitude")
    private Double pickupLatitude;

    @Column(name = "pickup_longitude")
    private Double pickupLongitude;

    private Double fare;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "vehicle_type", length = 32)
    private FareService.VehicleType vehicleType;

    @Column(name = "distance_km")
    private Double distanceKm;

    @Column(name = "duration_minutes")
    private Double durationMinutes;

    @Column(name = "base_fare")
    private Double baseFare;

    @Column(name = "distance_fare")
    private Double distanceFare;

    @Column(name = "time_fare")
    private Double timeFare;

    @Column(name = "minimum_fare_adjustment")
    private Double minimumFareAdjustment;

    @Column(name = "estimated_fare")
    private Double estimatedFare;

    @Column(name = "final_fare")
    private Double finalFare;

    @Column(name = "fare_finalized")
    private Boolean fareFinalized = Boolean.FALSE;

    @Enumerated(EnumType.STRING)
    private RideStatus status = RideStatus.REQUESTED;

    @Column(name = "scheduled")
    private Boolean scheduled = Boolean.FALSE;

    @Column(name = "scheduled_time")
    private LocalDateTime scheduledTime;

    private LocalDateTime createdAt = LocalDateTime.now();

    public Ride() {
    }

    public Long getId() {
        return id;
    }

    public User getRider() {
        return rider;
    }

    public void setRider(User rider) {
        this.rider = rider;
    }

    public User getDriver() {
        return driver;
    }

    public void setDriver(User driver) {
        this.driver = driver;
    }

    public String getPickupLocation() {
        return pickupLocation;
    }

    public void setPickupLocation(String pickupLocation) {
        this.pickupLocation = pickupLocation;
    }

    public String getDropLocation() {
        return dropLocation;
    }

    public void setDropLocation(String dropLocation) {
        this.dropLocation = dropLocation;
    }

    public Double getPickupLatitude() {
        return pickupLatitude;
    }

    public void setPickupLatitude(Double pickupLatitude) {
        this.pickupLatitude = pickupLatitude;
    }

    public Double getPickupLongitude() {
        return pickupLongitude;
    }

    public void setPickupLongitude(Double pickupLongitude) {
        this.pickupLongitude = pickupLongitude;
    }

    public Double getFare() {
        return fare;
    }

    public void setFare(Double fare) {
        this.fare = fare;
    }

    public FareService.VehicleType getVehicleType() {
        return vehicleType;
    }

    public void setVehicleType(FareService.VehicleType vehicleType) {
        this.vehicleType = vehicleType;
    }

    public Double getDistanceKm() {
        return distanceKm;
    }

    public void setDistanceKm(Double distanceKm) {
        this.distanceKm = distanceKm;
    }

    public Double getDurationMinutes() {
        return durationMinutes;
    }

    public void setDurationMinutes(Double durationMinutes) {
        this.durationMinutes = durationMinutes;
    }

    public Double getBaseFare() {
        return baseFare;
    }

    public void setBaseFare(Double baseFare) {
        this.baseFare = baseFare;
    }

    public Double getDistanceFare() {
        return distanceFare;
    }

    public void setDistanceFare(Double distanceFare) {
        this.distanceFare = distanceFare;
    }

    public Double getTimeFare() {
        return timeFare;
    }

    public void setTimeFare(Double timeFare) {
        this.timeFare = timeFare;
    }

    public Double getMinimumFareAdjustment() {
        return minimumFareAdjustment;
    }

    public void setMinimumFareAdjustment(Double minimumFareAdjustment) {
        this.minimumFareAdjustment = minimumFareAdjustment;
    }

    public Double getEstimatedFare() {
        return estimatedFare;
    }

    public void setEstimatedFare(Double estimatedFare) {
        this.estimatedFare = estimatedFare;
    }

    public Double getFinalFare() {
        return finalFare;
    }

    public void setFinalFare(Double finalFare) {
        this.finalFare = finalFare;
    }

    public boolean isFareFinalized() {
        return Boolean.TRUE.equals(fareFinalized);
    }

    public void setFareFinalized(boolean fareFinalized) {
        this.fareFinalized = fareFinalized;
    }

    public RideStatus getStatus() {
        return status;
    }

    public void setStatus(RideStatus status) {
        this.status = status;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public boolean isScheduled() {
        return Boolean.TRUE.equals(scheduled);
    }

    public void setScheduled(boolean scheduled) {
        this.scheduled = scheduled;
    }

    public LocalDateTime getScheduledTime() {
        return scheduledTime;
    }

    public void setScheduledTime(LocalDateTime scheduledTime) {
        this.scheduledTime = scheduledTime;
    }

    @Transient
    public boolean isEligibleForDispatch(LocalDateTime now) {
        if (!isScheduled()) {
            return true;
        }
        return scheduledTime != null && !scheduledTime.isAfter(now);
    }

    public enum RideStatus {
        REQUESTED,
        ACCEPTED,
        ONGOING,
        COMPLETED,
        CANCELLED
    }
}
