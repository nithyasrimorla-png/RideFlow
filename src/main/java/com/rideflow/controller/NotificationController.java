package com.rideflow.controller;

import com.rideflow.entity.Notification;
import com.rideflow.service.NotificationService;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/api/notifications")
@CrossOrigin(origins = "http://localhost:5173")
public class NotificationController {

    private final NotificationService notificationService;

    public NotificationController(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    private Long getAuthenticatedUserId(Jwt jwt) {
        try {
            return jwt == null ? null : Long.parseLong(jwt.getSubject());
        } catch (NumberFormatException | NullPointerException e) {
            return null;
        }
    }

    private String getAuthenticatedRole(Jwt jwt) {
        return jwt != null ? jwt.getClaimAsString("role") : null;
    }

    private boolean isAuthorizedUser(Long userId, String role) {
        return userId != null && ("RIDER".equals(role) || "DRIVER".equals(role));
    }

    private Map<String, Object> toResponse(Notification notification) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", notification.getId());
        response.put("recipientId", notification.getRecipientId());
        response.put("title", notification.getTitle());
        response.put("message", notification.getMessage());
        response.put("type", notification.getType().toString());
        response.put("rideId", notification.getRideId());
        response.put("read", notification.isRead());
        response.put("createdAt", notification.getCreatedAt().toString());
        return response;
    }

    @GetMapping
    public ResponseEntity<?> getMyNotifications(@AuthenticationPrincipal Jwt jwt) {
        Long userId = getAuthenticatedUserId(jwt);
        String role = getAuthenticatedRole(jwt);

        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Invalid authentication."));
        }

        if (!isAuthorizedUser(userId, role)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Access denied."));
        }

        List<Map<String, Object>> notifications = notificationService
                .getNotificationsForUser(userId)
                .stream()
                .map(this::toResponse)
                .toList();

        return ResponseEntity.ok(notifications);
    }

    @GetMapping("/unread-count")
    public ResponseEntity<?> getUnreadCount(@AuthenticationPrincipal Jwt jwt) {
        Long userId = getAuthenticatedUserId(jwt);
        String role = getAuthenticatedRole(jwt);

        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Invalid authentication."));
        }

        if (!isAuthorizedUser(userId, role)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Access denied."));
        }

        long unreadCount = notificationService.getUnreadCount(userId);
        return ResponseEntity.ok(Map.of("unreadCount", unreadCount));
    }

    @PutMapping("/{notificationId}/read")
    public ResponseEntity<?> markAsRead(
            @PathVariable Long notificationId,
            @AuthenticationPrincipal Jwt jwt) {

        Long userId = getAuthenticatedUserId(jwt);
        String role = getAuthenticatedRole(jwt);

        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Invalid authentication."));
        }

        if (!isAuthorizedUser(userId, role)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Access denied."));
        }

        try {
            Notification updated = notificationService.markAsRead(notificationId, userId);
            return ResponseEntity.ok(toResponse(updated));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", e.getMessage()));
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", e.getMessage()));
        }
    }

    @PutMapping("/read-all")
    public ResponseEntity<?> markAllAsRead(@AuthenticationPrincipal Jwt jwt) {
        Long userId = getAuthenticatedUserId(jwt);
        String role = getAuthenticatedRole(jwt);

        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Invalid authentication."));
        }

        if (!isAuthorizedUser(userId, role)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Access denied."));
        }

        int updatedCount = notificationService.markAllAsRead(userId);
        return ResponseEntity.ok(Map.of(
                "message", "All notifications marked as read",
                "updatedCount", updatedCount,
                "unreadCount", 0L
        ));
    }
}
