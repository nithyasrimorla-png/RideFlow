import { useCallback, useEffect, useRef, useState } from "react";
import { Bell, Check, CheckCheck, Clock3, LoaderCircle, X } from "lucide-react";
import api from "../api/axiosInstance";

const NOTIFICATION_API = "/notifications";
const POLL_INTERVAL_MS = 15000;

function formatNotificationTime(timestamp) {
  if (!timestamp) return "";
  const parsed = new Date(timestamp);
  if (Number.isNaN(parsed.getTime())) return "";

  return parsed.toLocaleString("en-IN", {
    day: "numeric",
    month: "short",
    hour: "2-digit",
    minute: "2-digit",
  });
}

export default function NotificationCenter({
  user,
  refreshSignal = 0,
  onNotificationClick,
}) {
  const [open, setOpen] = useState(false);
  const [notifications, setNotifications] = useState([]);
  const [unreadCount, setUnreadCount] = useState(0);
  const [loading, setLoading] = useState(false);
  const [markingAll, setMarkingAll] = useState(false);
  const [error, setError] = useState("");

  const containerRef = useRef(null);
  const isFetchingListRef = useRef(false);
  const prevUnreadRef = useRef(0);
  const openRef = useRef(open);
  openRef.current = open;

  const userId = user?.userId;

  const fetchNotifications = useCallback(
    async ({ silent = false } = {}) => {
      if (!userId || isFetchingListRef.current) return;
      isFetchingListRef.current = true;

      if (!silent) {
        setLoading(true);
      }

      try {
        const response = await api.get(NOTIFICATION_API);
        const list = Array.isArray(response.data) ? response.data : [];
        setNotifications(list);
        const computedUnread = list.filter((item) => !item.read).length;
        prevUnreadRef.current = computedUnread;
        setUnreadCount(computedUnread);
        setError("");
      } catch (err) {
        if (!silent) {
          setError(
            err.response?.data?.message || "Unable to load notifications."
          );
        }
      } finally {
        isFetchingListRef.current = false;
        if (!silent) {
          setLoading(false);
        }
      }
    },
    [userId]
  );

  const fetchUnreadCount = useCallback(async () => {
    if (!userId) return;
    try {
      const response = await api.get(`${NOTIFICATION_API}/unread-count`);
      const nextCount = Number(response.data?.unreadCount) || 0;
      const changed = nextCount !== prevUnreadRef.current;
      prevUnreadRef.current = nextCount;
      setUnreadCount(nextCount);

      if (openRef.current || changed) {
        await fetchNotifications({ silent: true });
      }
    } catch {
      // Keep polling quiet on transient background errors.
    }
  }, [userId, fetchNotifications]);

  // Initial load & automatic background polling without manual refresh.
  useEffect(() => {
    if (!userId) return;

    fetchNotifications({ silent: true });

    const intervalId = window.setInterval(() => {
      fetchUnreadCount();
    }, POLL_INTERVAL_MS);

    return () => window.clearInterval(intervalId);
  }, [userId, fetchNotifications, fetchUnreadCount]);

  // Sync whenever parent dashboard completes an action or refresh.
  useEffect(() => {
    if (!userId || refreshSignal === 0) return;
    fetchUnreadCount();
  }, [userId, refreshSignal, fetchUnreadCount]);

  // Close panel on outside click or Escape key.
  useEffect(() => {
    if (!open) return;

    const handlePointerDown = (event) => {
      if (
        containerRef.current &&
        !containerRef.current.contains(event.target)
      ) {
        setOpen(false);
      }
    };

    const handleKeyDown = (event) => {
      if (event.key === "Escape") {
        setOpen(false);
      }
    };

    document.addEventListener("mousedown", handlePointerDown);
    document.addEventListener("keydown", handleKeyDown);
    return () => {
      document.removeEventListener("mousedown", handlePointerDown);
      document.removeEventListener("keydown", handleKeyDown);
    };
  }, [open]);

  const handleTogglePanel = () => {
    const nextOpen = !open;
    setOpen(nextOpen);
    if (nextOpen) {
      fetchNotifications();
    }
  };

  const handleMarkAsRead = async (notificationId, event) => {
    if (event) {
      event.stopPropagation();
    }
    if (!notificationId) return;

    try {
      await api.put(`${NOTIFICATION_API}/${notificationId}/read`);
      setNotifications((prev) => {
        const next = prev.map((item) =>
          item.id === notificationId ? { ...item, read: true } : item
        );
        const nextUnread = next.filter((item) => !item.read).length;
        prevUnreadRef.current = nextUnread;
        setUnreadCount(nextUnread);
        return next;
      });
      setError("");
    } catch (err) {
      setError(
        err.response?.data?.message || "Unable to mark notification as read."
      );
    }
  };

  const handleMarkAllAsRead = async () => {
    if (markingAll || unreadCount === 0) return;
    setMarkingAll(true);

    try {
      await api.put(`${NOTIFICATION_API}/read-all`);
      setNotifications((prev) => prev.map((item) => ({ ...item, read: true })));
      prevUnreadRef.current = 0;
      setUnreadCount(0);
      setError("");
    } catch (err) {
      setError(
        err.response?.data?.message ||
          "Unable to mark all notifications as read."
      );
    } finally {
      setMarkingAll(false);
    }
  };

  const handleItemClick = async (notification) => {
    if (!notification.read) {
      await handleMarkAsRead(notification.id);
    }

    setOpen(false);

    if (typeof onNotificationClick === "function") {
      onNotificationClick(notification);
    }
  };

  return (
    <div className="notification-center" ref={containerRef}>
      <button
        type="button"
        className={`notification-bell-btn ${open ? "is-open" : ""}`}
        onClick={handleTogglePanel}
        aria-label={`Notifications (${unreadCount} unread)`}
        aria-expanded={open}
      >
        <Bell size={19} />
        {unreadCount > 0 && (
          <span className="notification-badge">
            {unreadCount > 99 ? "99+" : unreadCount}
          </span>
        )}
      </button>

      {open && (
        <div
          className="notification-panel"
          role="dialog"
          aria-label="Notifications"
        >
          <div className="notification-panel-header">
            <div>
              <h3>Notifications</h3>
              <span>
                {unreadCount > 0
                  ? `${unreadCount} unread`
                  : "All caught up"}
              </span>
            </div>

            <div className="notification-panel-actions">
              <button
                type="button"
                className="notification-mark-all-btn"
                onClick={handleMarkAllAsRead}
                disabled={markingAll || unreadCount === 0}
              >
                <CheckCheck size={14} />
                Mark all as read
              </button>

              <button
                type="button"
                className="notification-close-btn"
                onClick={() => setOpen(false)}
                aria-label="Close notifications"
              >
                <X size={16} />
              </button>
            </div>
          </div>

          {error && <div className="notification-error">{error}</div>}

          <div className="notification-list">
            {loading ? (
              <div className="notification-empty">
                <LoaderCircle size={22} className="ride-spin" />
                <p>Loading notifications...</p>
              </div>
            ) : notifications.length === 0 ? (
              <div className="notification-empty">
                <Bell size={24} />
                <p>No notifications yet.</p>
              </div>
            ) : (
              notifications.map((item) => (
                <div
                  key={item.id}
                  role="button"
                  tabIndex={0}
                  className={`notification-item ${
                    item.read ? "is-read" : "is-unread"
                  }`}
                  onClick={() => handleItemClick(item)}
                  onKeyDown={(event) => {
                    if (event.key === "Enter" || event.key === " ") {
                      event.preventDefault();
                      handleItemClick(item);
                    }
                  }}
                >
                  <div className="notification-item-top">
                    <div className="notification-title-row">
                      {!item.read && <span className="notification-unread-dot" />}
                      <strong>{item.title}</strong>
                    </div>

                    <span
                      className={`notification-read-pill ${
                        item.read ? "read" : "unread"
                      }`}
                    >
                      {item.read ? "Read" : "Unread"}
                    </span>
                  </div>

                  <p className="notification-message">{item.message}</p>

                  <div className="notification-item-footer">
                    <span className="notification-time">
                      <Clock3 size={12} />
                      {formatNotificationTime(item.createdAt)}
                    </span>

                    {!item.read && (
                      <button
                        type="button"
                        className="notification-mark-read-btn"
                        onClick={(event) => handleMarkAsRead(item.id, event)}
                      >
                        <Check size={13} />
                        Mark as read
                      </button>
                    )}
                  </div>
                </div>
              ))
            )}
          </div>
        </div>
      )}
    </div>
  );
}
