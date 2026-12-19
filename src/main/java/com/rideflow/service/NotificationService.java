package com.rideflow.service;

import com.rideflow.entity.Notification;
import com.rideflow.entity.Notification.NotificationType;
import com.rideflow.entity.Ride;
import com.rideflow.entity.User;
import com.rideflow.repository.NotificationRepository;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Supplier;

@Service
public class NotificationService {

    private static final DateTimeFormatter SCHEDULE_FORMAT =
            DateTimeFormatter.ofPattern("dd MMM yyyy, hh:mm a");

    private final NotificationRepository notificationRepository;
    private final TransactionTemplate isolatedTxTemplate;

    @Autowired
    public NotificationService(
            NotificationRepository notificationRepository,
            TransactionTemplate transactionTemplate) {
        this.notificationRepository = notificationRepository;
        if (transactionTemplate != null && transactionTemplate.getTransactionManager() != null) {
            TransactionTemplate requiresNew = new TransactionTemplate(transactionTemplate.getTransactionManager());
            requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.isolatedTxTemplate = requiresNew;
        } else {
            this.isolatedTxTemplate = null;
        }
    }

    public NotificationService(NotificationRepository notificationRepository) {
        this(notificationRepository, null);
    }

    private <T> T executeIsolated(Supplier<T> action) {
        if (isolatedTxTemplate != null) {
            return isolatedTxTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    public List<Notification> getNotificationsForUser(Long recipientId) {
        if (recipientId == null) {
            return List.of();
        }
        return notificationRepository.findByRecipientIdOrderByCreatedAtDescIdDesc(recipientId);
    }

    public long getUnreadCount(Long recipientId) {
        if (recipientId == null) {
            return 0L;
        }
        return notificationRepository.countByRecipientIdAndReadFalse(recipientId);
    }

    public Notification markAsRead(Long notificationId, Long authenticatedUserId) {
        if (notificationId == null || authenticatedUserId == null) {
            throw new IllegalArgumentException("Notification ID and user ID are required.");
        }

        Notification notification = notificationRepository.findById(notificationId)
                .orElseThrow(() -> new NoSuchElementException("Notification not found."));

        if (!notification.getRecipientId().equals(authenticatedUserId)) {
            throw new SecurityException("You can only modify your own notifications.");
        }

        if (!notification.isRead()) {
            notification.setRead(true);
            return notificationRepository.save(notification);
        }

        return notification;
    }

    public int markAllAsRead(Long authenticatedUserId) {
        if (authenticatedUserId == null) {
            return 0;
        }
        return notificationRepository.markAllAsReadByRecipientId(authenticatedUserId);
    }

    /**
     * Persists a notification if its deduplication key has not already been recorded.
     * Runs in an isolated {@code REQUIRES_NEW} transaction when a transaction manager
     * is available so a concurrent duplicate-key conflict never rolls back ride work.
     */
    public Notification createNotificationIfAbsent(
            Long recipientId,
            String title,
            String message,
            NotificationType type,
            Long rideId,
            String dedupKey) {

        if (recipientId == null || title == null || title.isBlank()
                || message == null || message.isBlank() || type == null) {
            return null;
        }

        try {
            return executeIsolated(() -> {
                if (dedupKey != null && notificationRepository.existsByDedupKey(dedupKey)) {
                    return null;
                }

                Notification notification = new Notification();
                notification.setRecipientId(recipientId);
                notification.setTitle(title);
                notification.setMessage(message);
                notification.setType(type);
                notification.setRideId(rideId);
                notification.setRead(false);
                notification.setDedupKey(dedupKey);

                return notificationRepository.saveAndFlush(notification);
            });
        } catch (DataIntegrityViolationException duplicate) {
            return null;
        }
    }

    public void notifyRideBooked(Ride ride) {
        if (ride == null || ride.getId() == null || ride.getRider() == null) {
            return;
        }

        Long riderId = ride.getRider().getId();
        String title = ride.isScheduled() ? "Ride Scheduled" : "Ride Booked";
        String message = ride.isScheduled() && ride.getScheduledTime() != null
                ? String.format(
                        "Scheduled ride #%d from %s to %s is set for %s.",
                        ride.getId(),
                        ride.getPickupLocation(),
                        ride.getDropLocation(),
                        ride.getScheduledTime().format(SCHEDULE_FORMAT)
                )
                : String.format(
                        "Your ride #%d from %s to %s has been booked.",
                        ride.getId(),
                        ride.getPickupLocation(),
                        ride.getDropLocation()
                );

        createNotificationIfAbsent(
                riderId,
                title,
                message,
                NotificationType.RIDE_BOOKED,
                ride.getId(),
                "RIDE_BOOKED:" + ride.getId() + ":" + riderId
        );
    }

    public void notifyDriverAssigned(Ride ride, User driver) {
        if (ride == null || ride.getId() == null || driver == null || driver.getId() == null) {
            return;
        }

        if (ride.getRider() != null && ride.getRider().getId() != null) {
            Long riderId = ride.getRider().getId();
            createNotificationIfAbsent(
                    riderId,
                    "Driver Assigned",
                    String.format(
                            "%s has been assigned to your ride #%d (%s to %s).",
                            driver.getName(),
                            ride.getId(),
                            ride.getPickupLocation(),
                            ride.getDropLocation()
                    ),
                    NotificationType.DRIVER_ASSIGNED,
                    ride.getId(),
                    "DRIVER_ASSIGNED:" + ride.getId() + ":" + riderId
            );
        }

        createNotificationIfAbsent(
                driver.getId(),
                "New Ride Assigned",
                String.format(
                        "Ride #%d from %s to %s has been assigned to you.",
                        ride.getId(),
                        ride.getPickupLocation(),
                        ride.getDropLocation()
                ),
                NotificationType.RIDE_ASSIGNED,
                ride.getId(),
                "DRIVER_RIDE_ASSIGNED:" + ride.getId() + ":" + driver.getId()
        );
    }

    public void notifyRideAccepted(Ride ride, User driver) {
        if (ride == null || ride.getId() == null || driver == null || driver.getId() == null) {
            return;
        }

        if (ride.getRider() != null && ride.getRider().getId() != null) {
            Long riderId = ride.getRider().getId();
            createNotificationIfAbsent(
                    riderId,
                    "Ride Accepted",
                    String.format(
                            "%s accepted your ride #%d and is heading to pickup.",
                            driver.getName(),
                            ride.getId()
                    ),
                    NotificationType.RIDE_ACCEPTED,
                    ride.getId(),
                    "RIDE_ACCEPTED:" + ride.getId() + ":" + riderId
            );
        }

        createNotificationIfAbsent(
                driver.getId(),
                "Ride Accepted",
                String.format(
                        "You accepted ride #%d from %s to %s.",
                        ride.getId(),
                        ride.getPickupLocation(),
                        ride.getDropLocation()
                ),
                NotificationType.RIDE_ACCEPTED,
                ride.getId(),
                "DRIVER_RIDE_ACCEPTED:" + ride.getId() + ":" + driver.getId()
        );
    }

    public void notifyRideStarted(Ride ride) {
        if (ride == null || ride.getId() == null || ride.getRider() == null) {
            return;
        }

        Long riderId = ride.getRider().getId();
        String driverName = ride.getDriver() != null ? ride.getDriver().getName() : "Your driver";

        createNotificationIfAbsent(
                riderId,
                "Ride Started",
                String.format(
                        "%s has started ride #%d to %s.",
                        driverName,
                        ride.getId(),
                        ride.getDropLocation()
                ),
                NotificationType.RIDE_STARTED,
                ride.getId(),
                "RIDE_STARTED:" + ride.getId() + ":" + riderId
        );
    }

    public void notifyRideCompleted(Ride ride) {
        if (ride == null || ride.getId() == null || ride.getRider() == null) {
            return;
        }

        Long riderId = ride.getRider().getId();

        createNotificationIfAbsent(
                riderId,
                "Ride Completed",
                String.format(
                        "Your ride #%d to %s has been completed.",
                        ride.getId(),
                        ride.getDropLocation()
                ),
                NotificationType.RIDE_COMPLETED,
                ride.getId(),
                "RIDE_COMPLETED:" + ride.getId() + ":" + riderId
        );
    }

    public void notifyRideCancelled(Ride ride, boolean cancelledByRider, Long assignedDriverId) {
        if (ride == null || ride.getId() == null) {
            return;
        }

        if (ride.getRider() != null && ride.getRider().getId() != null) {
            Long riderId = ride.getRider().getId();
            String message = cancelledByRider
                    ? String.format("Your ride #%d has been cancelled.", ride.getId())
                    : String.format("Ride #%d was cancelled by the driver.", ride.getId());

            createNotificationIfAbsent(
                    riderId,
                    "Ride Cancelled",
                    message,
                    NotificationType.RIDE_CANCELLED,
                    ride.getId(),
                    "RIDE_CANCELLED:" + ride.getId() + ":" + riderId
            );
        }

        if (cancelledByRider && assignedDriverId != null) {
            createNotificationIfAbsent(
                    assignedDriverId,
                    "Ride Cancelled by Rider",
                    String.format(
                            "The rider cancelled ride #%d (%s to %s).",
                            ride.getId(),
                            ride.getPickupLocation(),
                            ride.getDropLocation()
                    ),
                    NotificationType.RIDE_CANCELLED,
                    ride.getId(),
                    "DRIVER_RIDE_CANCELLED:" + ride.getId() + ":" + assignedDriverId
            );
        }
    }

    public void notifyScheduledRideEligibleForRider(Ride ride) {
        if (ride == null || ride.getId() == null || ride.getRider() == null) {
            return;
        }

        Long riderId = ride.getRider().getId();
        createNotificationIfAbsent(
                riderId,
                "Scheduled Ride Ready for Dispatch",
                String.format(
                        "Your scheduled ride #%d from %s to %s is now eligible for driver assignment.",
                        ride.getId(),
                        ride.getPickupLocation(),
                        ride.getDropLocation()
                ),
                NotificationType.SCHEDULED_RIDE_ELIGIBLE,
                ride.getId(),
                "RIDER_SCHEDULED_ELIGIBLE:" + ride.getId() + ":" + riderId
        );
    }

    public void notifyScheduledRideEligibleForDriver(Ride ride, Long driverId) {
        if (ride == null || ride.getId() == null || driverId == null) {
            return;
        }

        createNotificationIfAbsent(
                driverId,
                "Scheduled Ride Eligible",
                String.format(
                        "Scheduled ride #%d from %s to %s is now eligible for pickup.",
                        ride.getId(),
                        ride.getPickupLocation(),
                        ride.getDropLocation()
                ),
                NotificationType.SCHEDULED_RIDE_ELIGIBLE,
                ride.getId(),
                "DRIVER_SCHEDULED_ELIGIBLE:" + ride.getId() + ":" + driverId
        );
    }
}
