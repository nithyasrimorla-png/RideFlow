
import { useCallback, useEffect, useRef, useState } from "react";

import api from "./api/axiosInstance";

import DriverLocationSharing from "./components/DriverLocationSharing";
import NotificationCenter from "./components/NotificationCenter";
import FareBreakdownSummary from "./components/FareBreakdownSummary";

import {
  CarFront,
  MapPin,
  Navigation,
  Wallet,
  Clock3,
  RefreshCw,
  LogOut,
  CheckCircle2,
  Route,
  Play,
  Flag,
  AlertCircle,
  LoaderCircle,
  Power,
  Star,
  CalendarDays,
} from "lucide-react";

const RIDE_API = "/rides";
const DRIVER_API = "/drivers";
const REVIEW_API = "/reviews";
const REFRESH_INTERVAL = 15000;

function getErrorMessage(error) {
  return (
    error.response?.data?.message ||
    error.response?.data?.error ||
    error.message ||
    "Something went wrong. Please try again."
  );
}

function extractRides(data) {
  if (Array.isArray(data)) return data;
  if (Array.isArray(data?.rides)) return data.rides;
  if (Array.isArray(data?.content)) return data.content;
  if (Array.isArray(data?.data)) return data.data;
  return [];
}

function formatCurrency(amount) {
  return new Intl.NumberFormat("en-IN", {
    style: "currency",
    currency: "INR",
    maximumFractionDigits: 0,
  }).format(Number(amount) || 0);
}

function formatDate(dateValue) {
  if (!dateValue) return "Just now";

  const date = new Date(dateValue);

  if (Number.isNaN(date.getTime())) return "Recently";

  return date.toLocaleString("en-IN", {
    day: "numeric",
    month: "short",
    hour: "2-digit",
    minute: "2-digit",
  });
}

function StatCard({ icon: Icon, label, value, detail }) {
  return (
    <div className="driver-stat-card">
      <div className="driver-stat-icon">
        <Icon size={21} />
      </div>
      <div>
        <p className="driver-stat-label">{label}</p>
        <h3>{value}</h3>
        <span>{detail}</span>
      </div>
    </div>
  );
}

function RideCard({
  ride,
  type,
  loading,
  onAccept,
  onUpdateStatus,
  isHighlighted = false,
}) {
  const rideId = ride.rideId ?? ride.id;
  const pickup = ride.pickupLocation || "Pickup location unavailable";
  const drop = ride.dropLocation || "Drop location unavailable";
  const status = ride.status || "REQUESTED";
  const isFinalFare = Boolean(ride.fareFinalized || status === "COMPLETED");
  const fare = isFinalFare
    ? (ride.finalFare ?? ride.fare ?? ride.totalFare ?? 0)
    : (ride.estimatedFare ?? ride.fare ?? ride.totalFare ?? 0);
  const riderName =
    ride.riderName || ride.rider?.name || "RideFlow Rider";
  const isScheduled = Boolean(ride.scheduled);

  return (
    <article
      id={rideId ? `driver-ride-${rideId}` : undefined}
      className={`driver-ride-card ${
        isHighlighted ? "ride-card-highlighted" : ""
      }`}
    >
      <div className="driver-ride-top">
        <div>
          <div className="driver-status-group">
            <span className={`driver-status status-${status.toLowerCase()}`}>
              {status.replaceAll("_", " ")}
            </span>
            {ride.vehicleType && (
              <span className="ride-vehicle-badge">
                <CarFront size={13} />
                {ride.vehicleLabel || ride.vehicleType}
              </span>
            )}
            {isScheduled && (
              <span className="driver-scheduled-badge">
                <CalendarDays size={13} />
                Scheduled
              </span>
            )}
          </div>
          <p className="driver-ride-date">{formatDate(ride.createdAt)}</p>
        </div>

        <div className="driver-ride-fare">
          <span>{isFinalFare ? "Final fare" : "Estimated fare"}</span>
          <strong>{formatCurrency(fare)}</strong>
        </div>
      </div>

      {isScheduled && ride.scheduledTime && (
        <div className="driver-scheduled-time-banner">
          <Clock3 size={14} />
          <span>
            Scheduled pickup: <strong>{formatDate(ride.scheduledTime)}</strong>
          </span>
        </div>
      )}

      <div className="driver-route">
        <div className="driver-route-point">
          <span className="driver-route-dot pickup-dot" />
          <div>
            <small>Pickup location</small>
            <p>{pickup}</p>
          </div>
        </div>

        <div className="driver-route-line" />

        <div className="driver-route-point">
          <span className="driver-route-dot drop-dot" />
          <div>
            <small>Drop location</small>
            <p>{drop}</p>
          </div>
        </div>
      </div>

      {ride.fareBreakdown && (
        <FareBreakdownSummary
          breakdown={ride.fareBreakdown}
          isFinal={isFinalFare}
          compact
        />
      )}

      <div className="driver-ride-bottom">
        <div className="driver-rider-info">
          <div className="driver-rider-avatar">
            {riderName.charAt(0).toUpperCase()}
          </div>
          <div>
            <small>Rider</small>
            <strong>{riderName}</strong>
          </div>
        </div>

        {type === "scheduled" && (
          <span className="driver-scheduled-lock-note">
            <Clock3 size={15} />
            Opens at scheduled pickup time
          </span>
        )}

        {type === "available" && (
          <button
            className="driver-action-btn"
            onClick={() => onAccept(rideId)}
            disabled={loading || !rideId}
          >
            <CheckCircle2 size={17} />
            Accept Ride
          </button>
        )}

        {type === "accepted" && (
          <button
            className="driver-action-btn"
            onClick={() => onUpdateStatus(rideId, "ONGOING")}
            disabled={loading || !rideId}
          >
            <Play size={17} />
            Start Ride
          </button>
        )}

        {type === "ongoing" && (
          <button
            className="driver-action-btn complete-btn"
            onClick={() => onUpdateStatus(rideId, "COMPLETED")}
            disabled={loading || !rideId}
          >
            <Flag size={17} />
            Complete Ride
          </button>
        )}
      </div>
    </article>
  );
}

/* Active ride overview */

function ActiveRidePanel({ ride }) {
  if (!ride) return null;

  const status = ride.status || "ACCEPTED";
  const rideId = ride.rideId ?? ride.id;
  const isFinalFare = Boolean(ride.fareFinalized || status === "COMPLETED");
  const fare = isFinalFare
    ? (ride.finalFare ?? ride.fare ?? ride.totalFare ?? 0)
    : (ride.estimatedFare ?? ride.fare ?? ride.totalFare ?? 0);
  const riderName =
    ride.riderName || ride.rider?.name || "RideFlow Rider";

  const stages = [
    "REQUESTED",
    "ACCEPTED",
    "ONGOING",
    "COMPLETED",
  ];

  const currentStage = stages.indexOf(status);

  return (
    <section className="driver-active-panel">
      <div className="driver-active-heading">
        <div>
          <span className="driver-eyebrow">CURRENT TRIP</span>
          <h2>Your active ride</h2>
          <p>Track your current trip and its progress.</p>
        </div>

        <span className={`driver-status status-${status.toLowerCase()}`}>
          {status.replaceAll("_", " ")}
        </span>
      </div>

      <div className="driver-active-details">
        <div className="driver-active-route">
          <div className="driver-active-location">
            <span className="driver-active-dot pickup-dot" />
            <div>
              <small>PICKUP LOCATION</small>
              <strong>
                {ride.pickupLocation || "Pickup unavailable"}
              </strong>
            </div>
          </div>

          <div className="driver-active-route-line" />

          <div className="driver-active-location">
            <span className="driver-active-dot drop-dot" />
            <div>
              <small>DROP LOCATION</small>
              <strong>
                {ride.dropLocation || "Drop unavailable"}
              </strong>
            </div>
          </div>
        </div>

        <div className="driver-active-meta">
          <div>
            <small>RIDE ID</small>
            <strong>#{rideId ?? "N/A"}</strong>
          </div>

          <div>
            <small>RIDER</small>
            <strong>{riderName}</strong>
          </div>

          <div>
            <small>{isFinalFare ? "FINAL FARE" : "ESTIMATED FARE"}</small>
            <strong>{formatCurrency(fare)}</strong>
          </div>

          {ride.vehicleType && (
            <div>
              <small>VEHICLE TYPE</small>
              <strong>{ride.vehicleLabel || ride.vehicleType}</strong>
            </div>
          )}

          {ride.scheduled && ride.scheduledTime && (
            <div>
              <small>SCHEDULED PICKUP</small>
              <strong>{formatDate(ride.scheduledTime)}</strong>
            </div>
          )}
        </div>
      </div>

      {ride.fareBreakdown && (
        <FareBreakdownSummary
          breakdown={ride.fareBreakdown}
          isFinal={isFinalFare}
          compact
        />
      )}

      <div className="driver-progress">
        <h3>Ride progress</h3>

        <div className="driver-progress-track">
          {stages.map((stage, index) => {
            const completed = index < currentStage;
            const current = index === currentStage;

            return (
              <div
                key={stage}
                className={`driver-progress-step ${
                  completed ? "completed" : ""
                } ${current ? "current" : ""}`}
              >
                <span className="driver-progress-marker">
                  {completed ? (
                    <CheckCircle2 size={17} />
                  ) : (
                    index + 1
                  )}
                </span>

                <span>
                  {stage.charAt(0) +
                    stage.slice(1).toLowerCase()}
                </span>
              </div>
            );
          })}
        </div>
      </div>
    </section>
  );
}

export default function DriverDashboard({ user, onLogout }) {
  const [availableRides, setAvailableRides] = useState([]);
  const [scheduledRides, setScheduledRides] = useState([]);
  const [myRides, setMyRides] = useState([]);

  const [dashboardStats, setDashboardStats] = useState({
  totalRides: 0,
  completedRides: 0,
  activeRides: 0,
  totalEarnings: 0,
  averageRating: 0,
  totalReviews: 0,
});

  const [workStatus, setWorkStatus] = useState("OFFLINE");
  const [loading, setLoading] = useState(true);
  const [actionLoading, setActionLoading] = useState(false);
  const [availabilityLoading, setAvailabilityLoading] = useState(true);
  const [isOnline, setIsOnline] = useState(false);
  const [error, setError] = useState("");
  const [success, setSuccess] = useState("");
  const [activeTab, setActiveTab] = useState("available");
  const [highlightedRideId, setHighlightedRideId] = useState(null);
  const [notificationSignal, setNotificationSignal] = useState(0);

  const isFetchingRef = useRef(false);
  const highlightTimerRef = useRef(null);
  const driverId = user?.userId;

  const fetchDashboardData = useCallback(
    async ({ silent = false } = {}) => {
      if (!driverId) {
        setError(
          "Driver account information is missing. Please log in again."
        );
        setLoading(false);
        setAvailabilityLoading(false);
        return;
      }

      if (isFetchingRef.current) return;

      isFetchingRef.current = true;

      if (!silent) {
        setLoading(true);
        setError("");
      }

      try {
        const [
          availableResponse,
          scheduledResponse,
          myRidesResponse,
          dashboardResponse,
          ratingSummaryResponse,
        ] = await Promise.all([
          api.get(`${RIDE_API}/available/${driverId}`),
          api.get(`${RIDE_API}/scheduled/${driverId}`),
          api.get(`${RIDE_API}/driver/${driverId}`),
          api.get(`${DRIVER_API}/${driverId}/dashboard`),
          api
            .get(`${REVIEW_API}/drivers/${driverId}/summary`)
            .catch(() => ({ data: { averageRating: 0, totalReviews: 0 } })),
        ]);

        const fetchedAvailable = extractRides(availableResponse.data);
        const fetchedScheduled = extractRides(scheduledResponse.data);
        const fetchedMyRides = extractRides(myRidesResponse.data);

        setAvailableRides(fetchedAvailable);
        setScheduledRides(fetchedScheduled);
        setMyRides(fetchedMyRides);
        setNotificationSignal((prev) => prev + 1);

        const stats = dashboardResponse.data || {};
        const ratingSummary = ratingSummaryResponse.data || {};

        setDashboardStats({
          totalRides: Number(stats.totalRides) || 0,
          completedRides: Number(stats.completedRides) || 0,
          activeRides: Number(stats.activeRides) || 0,
          totalEarnings: Number(stats.totalEarnings) || 0,
          averageRating: Number(ratingSummary.averageRating) || 0,
          totalReviews: Number(ratingSummary.totalReviews) || 0,
        });

        const online =
          stats.availability === "ONLINE" ||
          stats.availability === true;

        setIsOnline(online);

        const backendWorkStatus = stats.workStatus;

        setWorkStatus(
          ["AVAILABLE", "BUSY", "OFFLINE"].includes(backendWorkStatus)
            ? backendWorkStatus
            : !online
              ? "OFFLINE"
              : Number(stats.activeRides) > 0
                ? "BUSY"
                : "AVAILABLE"
        );

        setError("");
        return {
          available: fetchedAvailable,
          scheduled: fetchedScheduled,
          myRides: fetchedMyRides,
        };
      } catch (requestError) {
        setError(getErrorMessage(requestError));
        return null;
      } finally {
        isFetchingRef.current = false;

        if (!silent) {
          setLoading(false);
          setAvailabilityLoading(false);
        }
      }
    },
    [driverId]
  );

  useEffect(() => {
    fetchDashboardData();

    const intervalId = window.setInterval(() => {
      fetchDashboardData({ silent: true });
    }, REFRESH_INTERVAL);

    return () => {
      window.clearInterval(intervalId);
      if (highlightTimerRef.current) {
        window.clearTimeout(highlightTimerRef.current);
      }
    };
  }, [fetchDashboardData]);

  const handleNotificationClick = useCallback(
    async (notification) => {
      const latest = await fetchDashboardData({ silent: true });
      const targetRideId = notification?.rideId;
      if (!targetRideId) return;

      const latestAvailable = latest?.available || availableRides;
      const latestScheduled = latest?.scheduled || scheduledRides;
      const latestMyRides = latest?.myRides || myRides;

      const matchMyRide = latestMyRides.find(
        (r) => (r.rideId ?? r.id) === targetRideId
      );
      if (matchMyRide) {
        if (matchMyRide.status === "ONGOING") {
          setActiveTab("ongoing");
        } else if (matchMyRide.status === "ACCEPTED") {
          setActiveTab("accepted");
        } else if (matchMyRide.status === "COMPLETED") {
          setActiveTab("completed");
        }
      } else if (
        latestAvailable.some((r) => (r.rideId ?? r.id) === targetRideId)
      ) {
        setActiveTab("available");
      } else if (
        latestScheduled.some((r) => (r.rideId ?? r.id) === targetRideId)
      ) {
        setActiveTab("scheduled");
      } else if (notification.type === "SCHEDULED_RIDE_ELIGIBLE") {
        setActiveTab("available");
      }

      setHighlightedRideId(targetRideId);
      if (highlightTimerRef.current) {
        window.clearTimeout(highlightTimerRef.current);
      }
      highlightTimerRef.current = window.setTimeout(() => {
        setHighlightedRideId(null);
      }, 2500);

      window.setTimeout(() => {
        const element =
          document.getElementById(`driver-ride-${targetRideId}`) ||
          document.querySelector(".driver-workspace");
        if (element) {
          element.scrollIntoView({ behavior: "smooth", block: "center" });
        }
      }, 80);
    },
    [fetchDashboardData, availableRides, scheduledRides, myRides]
  );

  const handleAvailabilityToggle = async () => {
    if (!driverId || availabilityLoading || actionLoading) return;

    if (isOnline && workStatus === "BUSY") {
      setError("Complete or cancel your active ride before going offline.");
      return;
    }

    const nextAvailability = !isOnline;

    setAvailabilityLoading(true);
    setError("");
    setSuccess("");

    try {
      const response = await api.put(
        `${DRIVER_API}/${driverId}/availability`,
        { available: nextAvailability }
      );

      setIsOnline(Boolean(response.data?.available));
      setWorkStatus(
        response.data?.workStatus ||
          (nextAvailability ? "AVAILABLE" : "OFFLINE")
      );

      setSuccess(
        nextAvailability
          ? "You're online and ready to receive ride requests!"
          : "You're offline. You won't receive new ride requests."
      );

      if (nextAvailability) {
        setActiveTab("available");
      }

      await fetchDashboardData();
    } catch (requestError) {
      setError(getErrorMessage(requestError));
      await fetchDashboardData({ silent: true });
    } finally {
      setAvailabilityLoading(false);
    }
  };

  const handleAcceptRide = async (rideId) => {
    if (!rideId) return;

    if (!isOnline) {
      setError("Go online before accepting a ride.");
      return;
    }

    if (workStatus === "BUSY") {
      setError("You already have an active ride. Complete it first.");
      return;
    }

    setActionLoading(true);
    setError("");
    setSuccess("");

    try {
      await api.put(`${RIDE_API}/${rideId}/accept/${driverId}`);

      setSuccess("Ride accepted successfully!");
      setActiveTab("accepted");

      await fetchDashboardData();
    } catch (requestError) {
      setError(getErrorMessage(requestError));
      await fetchDashboardData({ silent: true });
    } finally {
      setActionLoading(false);
    }
  };

  const handleUpdateStatus = async (rideId, status) => {
    if (!rideId) return;

    setActionLoading(true);
    setError("");
    setSuccess("");

    try {
      await api.put(`${RIDE_API}/${rideId}/status/${driverId}`, {
        status,
      });

      setSuccess(
        status === "ONGOING"
          ? "Ride started successfully!"
          : "Ride completed successfully!"
      );

      await fetchDashboardData();
    } catch (requestError) {
      setError(getErrorMessage(requestError));
    } finally {
      setActionLoading(false);
    }
  };

  const acceptedRides = myRides.filter(
    (ride) => ride.status === "ACCEPTED"
  );

  const ongoingRides = myRides.filter(
    (ride) => ride.status === "ONGOING"
  );

  const completedRides = myRides.filter(
    (ride) => ride.status === "COMPLETED"
  );

  // Display and track the current active ride.
  const activeRide = ongoingRides[0] || acceptedRides[0];
  const trackingRide = activeRide;

  const displayedRides =
    activeTab === "available"
      ? workStatus === "AVAILABLE"
        ? availableRides
        : []
      : activeTab === "scheduled"
        ? scheduledRides
        : activeTab === "accepted"
          ? acceptedRides
          : activeTab === "ongoing"
            ? ongoingRides
            : completedRides;

  const tabTitle = {
    available: "Available ride requests",
    scheduled: "Upcoming scheduled rides",
    accepted: "Accepted rides",
    ongoing: "Ongoing rides",
    completed: "Completed rides",
  };

  return (
    <div className="driver-dashboard">
      <header className="driver-header">
        <a href="/" className="driver-brand">
          <span className="driver-brand-icon">
            <CarFront size={23} />
          </span>
          <span>
            Ride<span>Flow</span>
          </span>
        </a>

        <div className="driver-header-right">
          <NotificationCenter
            user={user}
            refreshSignal={notificationSignal}
            onNotificationClick={handleNotificationClick}
          />

          <div className="driver-profile">
            <div className="driver-profile-avatar">
              {(user?.name || "D").charAt(0).toUpperCase()}
            </div>
            <div>
              <strong>{user?.name || "Driver"}</strong>
              <small>Driver account</small>
            </div>
          </div>

          <button
            className="driver-logout-btn"
            onClick={onLogout}
            title="Logout"
          >
            <LogOut size={17} />
            <span>Logout</span>
          </button>
        </div>
      </header>

      <main className="driver-main">
        <section className="driver-welcome">
          <div>
            <span className="driver-eyebrow">DRIVER WORKSPACE</span>
            <h1>
              Welcome back, {user?.name?.split(" ")[0] || "Driver"}!
            </h1>
            <p>Manage your rides and track your driving activity.</p>

            <div
              className={`driver-availability ${
                workStatus === "AVAILABLE"
                  ? "is-online"
                  : workStatus === "BUSY"
                    ? "is-busy"
                    : "is-offline"
              }`}
            >
              <span className="driver-availability-dot" />
              <span>
                {workStatus === "AVAILABLE"
                  ? "You're Available"
                  : workStatus === "BUSY"
                    ? "You're Busy — Active Ride"
                    : "You're Offline"}
              </span>
            </div>
          </div>

          <div className="driver-welcome-actions">
            <button
              className={`driver-availability-btn ${
                isOnline ? "online" : "offline"
              }`}
              onClick={handleAvailabilityToggle}
              disabled={
                availabilityLoading ||
                loading ||
                actionLoading ||
                (isOnline && workStatus === "BUSY")
              }
              title={
                workStatus === "BUSY"
                  ? "Complete or cancel your active ride before going offline"
                  : ""
              }
            >
              {availabilityLoading ? (
                <LoaderCircle size={17} className="driver-spin" />
              ) : (
                <Power size={17} />
              )}

              {availabilityLoading
                ? "Updating..."
                : workStatus === "BUSY"
                  ? "Busy on Active Ride"
                  : isOnline
                    ? "Go Offline"
                    : "Go Online"}
            </button>

            <button
              className="driver-refresh-btn"
              onClick={fetchDashboardData}
              disabled={loading || actionLoading || availabilityLoading}
            >
              <RefreshCw
                size={17}
                className={loading ? "driver-spin" : ""}
              />
              Refresh
            </button>
          </div>
        </section>

        {error && (
          <div className="driver-alert driver-alert-error">
            <AlertCircle size={18} />
            <span>{error}</span>
          </div>
        )}

        {success && (
          <div className="driver-alert driver-alert-success">
            <CheckCircle2 size={18} />
            <span>{success}</span>
            <button onClick={() => setSuccess("")}>×</button>
          </div>
        )}

        <section className="driver-stats-grid">
          <StatCard
            icon={Route}
            label="Total rides"
            value={dashboardStats.totalRides}
            detail="Your assigned rides"
          />

          <StatCard
            icon={CheckCircle2}
            label="Completed rides"
            value={dashboardStats.completedRides}
            detail="Successfully completed"
          />

          <StatCard
            icon={Clock3}
            label="Active rides"
            value={dashboardStats.activeRides}
            detail="Accepted and ongoing"
          />

          <StatCard
            icon={Wallet}
            label="Total earnings"
            value={formatCurrency(dashboardStats.totalEarnings)}
            detail="From completed rides"
          />

          <StatCard
            icon={Star}
            label="Driver Rating"
            value={
              dashboardStats.totalReviews > 0
                ? `${Number(dashboardStats.averageRating).toFixed(1)} / 5`
                : "No ratings"
            }
            detail={
              dashboardStats.totalReviews > 0
                ? `${dashboardStats.totalReviews} ${
                    dashboardStats.totalReviews === 1 ? "review" : "reviews"
                  }`
                : "Awaiting first review"
            }
          />
        </section>

        {isOnline && (
          <DriverLocationSharing
            rideId={trackingRide ? (trackingRide.rideId ?? trackingRide.id) : null}
            driverId={driverId}
            isOnline={isOnline}
            rideStatus={trackingRide?.status ?? null}
            onRideAssigned={() => fetchDashboardData({ silent: true })}
          />
        )}

        <ActiveRidePanel ride={activeRide} />

        <section className="driver-workspace">
          <div className="driver-section-heading">
            <div>
              <span className="driver-eyebrow">RIDE MANAGEMENT</span>
              <h2>Your rides</h2>
            </div>

            <span className="driver-live-label">
              <span />
              Auto-refresh every 15 seconds
            </span>
          </div>

          <div className="driver-tabs">
            <button
              className={activeTab === "available" ? "active" : ""}
              onClick={() => setActiveTab("available")}
            >
              Available
              <span>
                {workStatus === "AVAILABLE" ? availableRides.length : 0}
              </span>
            </button>

            <button
              className={activeTab === "scheduled" ? "active" : ""}
              onClick={() => setActiveTab("scheduled")}
            >
              Scheduled
              <span>{scheduledRides.length}</span>
            </button>

            <button
              className={activeTab === "accepted" ? "active" : ""}
              onClick={() => setActiveTab("accepted")}
            >
              Accepted
              <span>{acceptedRides.length}</span>
            </button>

            <button
              className={activeTab === "ongoing" ? "active" : ""}
              onClick={() => setActiveTab("ongoing")}
            >
              Ongoing
              <span>{ongoingRides.length}</span>
            </button>

            <button
              className={activeTab === "completed" ? "active" : ""}
              onClick={() => setActiveTab("completed")}
            >
              Completed
              <span>{completedRides.length}</span>
            </button>
          </div>

          <div className="driver-rides-heading">
            <h3>{tabTitle[activeTab]}</h3>
            <span>
              {displayedRides.length}{" "}
              {displayedRides.length === 1 ? "ride" : "rides"}
            </span>
          </div>

          {loading ? (
            <div className="driver-empty-state">
              <LoaderCircle className="driver-spin" size={32} />
              <h3>Loading your rides...</h3>
              <p>Please wait while we fetch the latest information.</p>
            </div>
          ) : activeTab === "available" && workStatus === "OFFLINE" ? (
            <div className="driver-empty-state">
              <div className="driver-empty-icon">
                <Power size={27} />
              </div>
              <h3>You're currently offline</h3>
              <p>Go online to view and accept new ride requests.</p>

              <button
                className="driver-empty-refresh"
                onClick={handleAvailabilityToggle}
                disabled={availabilityLoading}
              >
                <Power size={16} />
                Go Online
              </button>
            </div>
          ) : activeTab === "available" && workStatus === "BUSY" ? (
            <div className="driver-empty-state">
              <div className="driver-empty-icon">
                <Clock3 size={27} />
              </div>
              <h3>You're handling an active ride</h3>
              <p>
                Complete or cancel your current active ride before accepting
                another request.
              </p>
              <button
                className="driver-empty-refresh"
                onClick={() =>
                  setActiveTab(
                    ongoingRides.length > 0 ? "ongoing" : "accepted"
                  )
                }
              >
                View active ride
              </button>
            </div>
          ) : displayedRides.length === 0 ? (
            <div className="driver-empty-state">
              <div className="driver-empty-icon">
                {activeTab === "available" ? (
                  <Navigation size={27} />
                ) : activeTab === "scheduled" ? (
                  <CalendarDays size={27} />
                ) : (
                  <MapPin size={27} />
                )}
              </div>

              <h3>
                {activeTab === "available"
                  ? "No ride requests available"
                  : activeTab === "scheduled"
                    ? "No upcoming scheduled rides"
                    : `No ${activeTab} rides yet`}
              </h3>

              <p>
                {activeTab === "available"
                  ? "New ride requests will appear here when available."
                  : activeTab === "scheduled"
                    ? "Scheduled rides booked for future pickup times will appear here."
                    : "Your rides will appear here as you accept and complete them."}
              </p>

              <button
                className="driver-empty-refresh"
                onClick={fetchDashboardData}
              >
                <RefreshCw size={16} />
                Check again
              </button>
            </div>
          ) : (
            <div className="driver-rides-list">
              {displayedRides.map((ride) => {
                const rideId = ride.rideId ?? ride.id;
                return (
                  <RideCard
                    key={rideId}
                    ride={ride}
                    type={activeTab}
                    loading={actionLoading}
                    onAccept={handleAcceptRide}
                    onUpdateStatus={handleUpdateStatus}
                    isHighlighted={highlightedRideId === rideId}
                  />
                );
              })}
            </div>
          )}
        </section>

        <footer className="driver-footer">
          <span>© {new Date().getFullYear()} RideFlow</span>
          <span>Drive safely. Ride smoothly.</span>
        </footer>
      </main>
    </div>
  );
}
