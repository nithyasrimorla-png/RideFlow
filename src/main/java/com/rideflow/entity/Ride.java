
package com.rideflow.entity;

import jakarta.persistence.*;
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
