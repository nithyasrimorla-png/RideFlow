
import { useCallback, useEffect, useRef, useState } from "react";
import {
  CarFront,
  MapPin,
  Navigation,
  Wallet,
  Clock3,
  ArrowRight,
  LogOut,
  RefreshCw,
  CheckCircle2,
  CalendarDays,
  Route,
  AlertCircle,
  LoaderCircle,
  UserRound,
  XCircle,
} from "lucide-react";

import api from "./api/axiosInstance";
import RideLocationPicker from "./components/RideLocationPicker";
import RiderLiveTracking from "./components/RiderLiveTracking";
import RideReviewSection from "./components/RideReviewSection";
import NotificationCenter from "./components/NotificationCenter";
import FareBreakdownSummary from "./components/FareBreakdownSummary";

const RIDE_API = "/rides";
const FARE_API = "/fares";
const REFRESH_INTERVAL = 15000;

const DEFAULT_VEHICLE_RATES = [
  {
    vehicleType: "AUTO",
    vehicleLabel: "Auto",
    baseFare: 30,
    ratePerKm: 9,
    ratePerMinute: 1,
    minimumFare: 35,
  },
  {
    vehicleType: "STANDARD",
    vehicleLabel: "Standard",
    baseFare: 40,
    ratePerKm: 12,
    ratePerMinute: 0,
    minimumFare: 50,
  },
  {
    vehicleType: "SEDAN",
    vehicleLabel: "Sedan",
    baseFare: 55,
    ratePerKm: 15,
    ratePerMinute: 2,
    minimumFare: 75,
  },
  {
    vehicleType: "SUV",
    vehicleLabel: "SUV",
    baseFare: 75,
    ratePerKm: 19,
    ratePerMinute: 2.5,
    minimumFare: 100,
  },
];

const RIDE_STEPS = [
  "REQUESTED",
  "ACCEPTED",
  "ONGOING",
  "COMPLETED",
];

function getLocalDateInputValue(date = new Date()) {
  const year = date.getFullYear();
  const month = String(date.getMonth() + 1).padStart(2, "0");
  const day = String(date.getDate()).padStart(2, "0");
  return `${year}-${month}-${day}`;
}

function getLocalTimeInputValue(date = new Date()) {
  const hours = String(date.getHours()).padStart(2, "0");
  const minutes = String(date.getMinutes()).padStart(2, "0");
  return `${hours}:${minutes}`;
}

function formatDate(date) {
  if (!date) return "Date unavailable";

  const parsedDate = new Date(date);

  if (Number.isNaN(parsedDate.getTime())) {
    return "Date unavailable";
  }

  return parsedDate.toLocaleString("en-IN", {
    day: "numeric",
    month: "short",
    year: "numeric",
    hour: "2-digit",
    minute: "2-digit",
  });
}

function formatCurrency(amount) {
  return new Intl.NumberFormat("en-IN", {
    style: "currency",
    currency: "INR",
    maximumFractionDigits: 2,
  }).format(Number(amount || 0));
}

function formatCoordinates(coordinates) {
  if (!Array.isArray(coordinates) || coordinates.length !== 2) {
    return "";
  }

  const [latitude, longitude] = coordinates;

  return `Lat: ${latitude.toFixed(5)}, Lng: ${longitude.toFixed(5)}`;
}

function getErrorMessage(err, fallback) {
  return (
    err.response?.data?.message ||
    err.response?.data?.error ||
    fallback
  );
}

function RideProgress({ status }) {
  const currentStep = RIDE_STEPS.indexOf(status);

  if (status === "CANCELLED") {
    return (
      <div className="ride-progress ride-progress-cancelled">
        <span className="ride-progress-cancelled-label">
          <AlertCircle size={15} />
          Ride cancelled
        </span>
      </div>
    );
  }

  return (
    <div className="ride-progress">
      {RIDE_STEPS.map((step, index) => {
        const completed = currentStep >= index;
        const current = currentStep === index;

        return (
          <div
            className={`ride-progress-step ${
              completed ? "completed" : ""
            } ${current ? "current" : ""}`}
            key={step}
          >
            <div className="ride-progress-marker">
              {completed ? (
                <CheckCircle2 size={16} />
              ) : (
                <span>{index + 1}</span>
              )}
            </div>

            <small>{step}</small>
          </div>
        );
      })}
    </div>
  );
}

function RiderDashboard({ user, onLogout }) {
  const [rides, setRides] = useState([]);
  const [loadingRides, setLoadingRides] = useState(true);

  const [pickupLocation, setPickupLocation] = useState("");
  const [dropLocation, setDropLocation] = useState("");
  const [distanceKm, setDistanceKm] = useState("");
  const [durationMinutes, setDurationMinutes] = useState(0);
  const [vehicleType, setVehicleType] = useState("STANDARD");
  const [vehicleRates, setVehicleRates] = useState(DEFAULT_VEHICLE_RATES);
  const [pickupCoordinates, setPickupCoordinates] = useState(null);
  const [bookingType, setBookingType] = useState("NOW");
  const [scheduledDate, setScheduledDate] = useState("");
  const [scheduledTime, setScheduledTime] = useState("");

  const [mapResetKey, setMapResetKey] = useState(0);

  const [fare, setFare] = useState(null);
  const [loadingFare, setLoadingFare] = useState(false);
  const [booking, setBooking] = useState(false);

  const [cancelingRideId, setCancelingRideId] = useState(null);
  const [highlightedRideId, setHighlightedRideId] = useState(null);
  const [notificationSignal, setNotificationSignal] = useState(0);

  const [error, setError] = useState("");
  const [success, setSuccess] = useState("");

  const isFetchingRef = useRef(false);
  const highlightTimerRef = useRef(null);

  // Receive readable addresses and route details from the map.
  const handleRouteChange = useCallback((route) => {
    setFare(null);
    setError("");
    setSuccess("");

    if (!route) {
      setPickupLocation("");
      setDropLocation("");
      setDistanceKm("");
      setDurationMinutes(0);
      setPickupCoordinates(null);
      return;
    }

    setPickupLocation(
      route.pickupAddress || formatCoordinates(route.pickup)
    );

    setDropLocation(
      route.destinationAddress ||
        formatCoordinates(route.destination)
    );

    setDistanceKm(String(route.distanceKm));
    setDurationMinutes(Number(route.durationMinutes) || 0);

    if (Array.isArray(route.pickup) && route.pickup.length === 2) {
      setPickupCoordinates({
        latitude: route.pickup[0],
        longitude: route.pickup[1],
      });
    } else {
      setPickupCoordinates(null);
    }
  }, []);

  // Fetch rider's ride history.
  const fetchRides = useCallback(
    async ({ silent = false } = {}) => {
      if (!user?.userId) {
        setError(
          "Rider account information is missing. Please log in again."
        );
        setLoadingRides(false);
        return;
      }

      if (isFetchingRef.current) return;

      isFetchingRef.current = true;

      if (!silent) {
        setLoadingRides(true);
        setError("");
      }

      try {
        const response = await api.get(
          `${RIDE_API}/rider/${user.userId}`
        );

        const fetchedRides = Array.isArray(response.data)
          ? response.data
          : [];

        setRides(fetchedRides);
        setNotificationSignal((prev) => prev + 1);
        setError("");
      } catch (err) {
        setError(
          getErrorMessage(
            err,
            "Unable to load your ride history."
          )
        );
      } finally {
        isFetchingRef.current = false;

        if (!silent) {
          setLoadingRides(false);
        }
      }
    },
    [user?.userId]
  );

  // Fetch backend-configured vehicle rate cards on mount.
  useEffect(() => {
    let active = true;
    api
      .get(`${FARE_API}/rates`)
      .then((response) => {
        if (active && Array.isArray(response.data) && response.data.length > 0) {
          setVehicleRates(response.data);
        }
      })
      .catch(() => {
        // Keep fallback rates matching backend defaults until next successful request.
      });
    return () => {
      active = false;
    };
  }, []);

  // Automatically recalculate estimated fare whenever route or vehicle type changes.
  useEffect(() => {
    const distance = Number(distanceKm);
    if (
      !pickupLocation ||
      !dropLocation ||
      pickupLocation === dropLocation ||
      !Number.isFinite(distance) ||
      distance <= 0
    ) {
      setFare(null);
      return;
    }

    let cancelled = false;
    setLoadingFare(true);

    api
      .post(`${FARE_API}/calculate`, {
        distanceKm: distance,
        durationMinutes: Number(durationMinutes) || 0,
        vehicleType,
      })
      .then((response) => {
        if (!cancelled) {
          setFare(response.data);
        }
      })
      .catch(() => {
        if (!cancelled) {
          setFare(null);
        }
      })
      .finally(() => {
        if (!cancelled) {
          setLoadingFare(false);
        }
      });

    return () => {
      cancelled = true;
    };
  }, [pickupLocation, dropLocation, distanceKm, durationMinutes, vehicleType]);

  // Initial load and automatic ride history refresh.
  useEffect(() => {
    fetchRides();

    const intervalId = window.setInterval(() => {
      fetchRides({ silent: true });
    }, REFRESH_INTERVAL);

    return () => {
      window.clearInterval(intervalId);
      if (highlightTimerRef.current) {
        window.clearTimeout(highlightTimerRef.current);
      }
    };
  }, [fetchRides]);

  const handleNotificationClick = useCallback(
    async (notification) => {
      await fetchRides({ silent: true });

      if (!notification?.rideId) {
        return;
      }

      setHighlightedRideId(notification.rideId);
      if (highlightTimerRef.current) {
        window.clearTimeout(highlightTimerRef.current);
      }
      highlightTimerRef.current = window.setTimeout(() => {
        setHighlightedRideId(null);
      }, 2500);

      window.setTimeout(() => {
        const element = document.getElementById(
          `rider-ride-${notification.rideId}`
        );
        if (element) {
          element.scrollIntoView({ behavior: "smooth", block: "center" });
        }
      }, 80);
    },
    [fetchRides]
  );

  const validateScheduledSelection = useCallback(() => {
    if (bookingType !== "SCHEDULED") {
      return null;
    }

    if (!scheduledDate || !scheduledTime) {
      return "Please select both a pickup date and time for your scheduled ride.";
    }

    const parsed = new Date(`${scheduledDate}T${scheduledTime}`);
    if (Number.isNaN(parsed.getTime())) {
      return "Please enter a valid scheduled pickup date and time.";
    }

    if (parsed.getTime() <= Date.now()) {
      return "Scheduled pickup date and time must be in the future.";
    }

    return null;
  }, [bookingType, scheduledDate, scheduledTime]);

  // Calculate fare using the map's driving distance.
  const handleFareEstimate = async (event) => {
    event.preventDefault();

    setError("");
    setSuccess("");
    setFare(null);

    const distance = Number(distanceKm);

    if (!pickupLocation || !dropLocation) {
      setError(
        "Please select both pickup and destination on the map."
      );
      return;
    }

    if (!Number.isFinite(distance) || distance <= 0) {
      setError(
        "Please select two valid locations to calculate the route."
      );
      return;
    }

    if (pickupLocation === dropLocation) {
      setError("Pickup and destination cannot be the same.");
      return;
    }

    const scheduleError = validateScheduledSelection();
    if (scheduleError) {
      setError(scheduleError);
      return;
    }

    setLoadingFare(true);

    try {
      const response = await api.post(
        `${FARE_API}/calculate`,
        {
          distanceKm: distance,
          durationMinutes: Number(durationMinutes) || 0,
          vehicleType,
        }
      );

      setFare(response.data);
    } catch (err) {
      setError(
        getErrorMessage(
          err,
          "Unable to calculate fare. Please check the backend."
        )
      );
    } finally {
      setLoadingFare(false);
    }
  };

  // Book a ride using readable addresses and calculated distance.
  const handleBookRide = async () => {
    if (!fare) {
      setError("Please calculate the fare before booking.");
      return;
    }

    if (!pickupLocation || !dropLocation || !distanceKm) {
      setError(
        "Please select your pickup and destination on the map."
      );
      return;
    }

    const scheduleError = validateScheduledSelection();
    if (scheduleError) {
      setError(scheduleError);
      return;
    }

    setBooking(true);
    setError("");
    setSuccess("");

    try {
      const bookingPayload = {
        riderId: user.userId,
        pickupLocation,
        dropLocation,
        distanceKm: Number(distanceKm),
        durationMinutes: Number(durationMinutes) || 0,
        vehicleType,
        bookingType,
        scheduled: bookingType === "SCHEDULED",
      };

      if (bookingType === "SCHEDULED") {
        bookingPayload.scheduledTime = `${scheduledDate}T${scheduledTime}`;
      }

      // Include pickup coordinates when available so the backend can use
      // proximity-based driver assignment.
      if (
        pickupCoordinates &&
        typeof pickupCoordinates.latitude === "number" &&
        typeof pickupCoordinates.longitude === "number" &&
        isFinite(pickupCoordinates.latitude) &&
        isFinite(pickupCoordinates.longitude)
      ) {
        bookingPayload.pickupLatitude = pickupCoordinates.latitude;
        bookingPayload.pickupLongitude = pickupCoordinates.longitude;
      }

      const response = await api.post(
        `${RIDE_API}/book`,
        bookingPayload
      );

      setSuccess(
        response.data.message ||
          "Your ride has been booked successfully!"
      );

      setPickupLocation("");
      setDropLocation("");
      setDistanceKm("");
      setDurationMinutes(0);
      setVehicleType("STANDARD");
      setFare(null);
      setPickupCoordinates(null);
      setBookingType("NOW");
      setScheduledDate("");
      setScheduledTime("");

      // Reset map markers, route, and addresses.
      setMapResetKey((previous) => previous + 1);

      await fetchRides();
    } catch (err) {
      setError(
        getErrorMessage(
          err,
          "Unable to book your ride. Please try again."
        )
      );
    } finally {
      setBooking(false);
    }
  };

  // Cancel REQUESTED or ACCEPTED rides.
  const handleCancelRide = async (ride) => {
    const canCancel = ["REQUESTED", "ACCEPTED"].includes(
      ride.status
    );

    if (!canCancel) {
      setError("This ride can no longer be cancelled.");
      return;
    }

    const confirmed = window.confirm(
      `Are you sure you want to cancel Ride #${ride.rideId}?`
    );

    if (!confirmed) return;

    setCancelingRideId(ride.rideId);
    setError("");
    setSuccess("");

    try {
      const response = await api.put(
        `${RIDE_API}/${ride.rideId}/cancel/${user.userId}`
      );

      setRides((previousRides) =>
        previousRides.map((item) =>
          item.rideId === ride.rideId
            ? { ...item, status: "CANCELLED" }
            : item
        )
      );

      setSuccess(
        response.data?.message ||
          `Ride #${ride.rideId} has been cancelled successfully.`
      );

      await fetchRides({ silent: true });
    } catch (err) {
      setError(
        getErrorMessage(
          err,
          "Unable to cancel this ride. Please try again."
        )
      );
    } finally {
      setCancelingRideId(null);
    }
  };

  const requestedRides = rides.filter(
    (ride) => ride.status === "REQUESTED"
  ).length;

  const completedRides = rides.filter(
    (ride) => ride.status === "COMPLETED"
  ).length;

  const activeRides = rides.filter(
    (ride) => ["ACCEPTED", "ONGOING"].includes(ride.status)
  ).length;

  const scheduledRidesList = rides.filter((ride) => Boolean(ride.scheduled));
  const immediateRidesList = rides.filter((ride) => !ride.scheduled);

  const todayLocalDate = getLocalDateInputValue();
  const minLocalTime =
    scheduledDate === todayLocalDate ? getLocalTimeInputValue() : undefined;

  const renderRideItem = (ride) => {
    const canCancel = ["REQUESTED", "ACCEPTED"].includes(ride.status);
    const isCanceling = cancelingRideId === ride.rideId;
    const isFinalFare = Boolean(
      ride.fareFinalized || ride.status === "COMPLETED"
    );
    const displayFare = isFinalFare
      ? (ride.finalFare ?? ride.fare)
      : (ride.estimatedFare ?? ride.fare);

    return (
      <article
        id={`rider-ride-${ride.rideId}`}
        className={`ride-history-item ${
          highlightedRideId === ride.rideId ? "ride-card-highlighted" : ""
        }`}
        key={ride.rideId}
      >
        <div className="ride-history-top">
          <div className="ride-id-group">
            <span className="ride-id">Ride #{ride.rideId}</span>
            {ride.vehicleType && (
              <span className="ride-vehicle-badge">
                <CarFront size={13} />
                {ride.vehicleLabel || ride.vehicleType}
              </span>
            )}
            {ride.scheduled && (
              <span className="ride-scheduled-badge">
                <CalendarDays size={13} />
                Scheduled
              </span>
            )}
          </div>

          <span
            className={`ride-status ride-status-${ride.status?.toLowerCase()}`}
          >
            {ride.status}
          </span>
        </div>

        {ride.scheduled && ride.scheduledTime && (
          <div className="ride-scheduled-time-banner">
            <Clock3 size={14} />
            <span>
              Scheduled pickup: <strong>{formatDate(ride.scheduledTime)}</strong>
            </span>
          </div>
        )}

        <div className="ride-route">
          <div className="ride-route-line">
            <span className="route-dot pickup-dot" />
            <span>{ride.pickupLocation}</span>
          </div>

          <div className="ride-route-line">
            <span className="route-dot drop-dot" />
            <span>{ride.dropLocation}</span>
          </div>
        </div>

        <div className="ride-history-bottom">
          <span>Booked {formatDate(ride.createdAt)}</span>

          <div className="ride-fare-label-group">
            <small>{isFinalFare ? "Final fare" : "Estimated fare"}</small>
            <strong>{formatCurrency(displayFare)}</strong>
          </div>
        </div>

        {ride.fareBreakdown && (
          <FareBreakdownSummary
            breakdown={ride.fareBreakdown}
            isFinal={isFinalFare}
            compact
          />
        )}

        <div className="ride-driver-name">
          <UserRound size={15} />

          <span>Driver: {ride.driverName || "Not assigned"}</span>
        </div>

        <RideProgress status={ride.status} />

        {/* Rating and feedback for completed rides */}
        {ride.status === "COMPLETED" && (
          <RideReviewSection
            rideId={ride.rideId}
            driverName={ride.driverName}
          />
        )}

        {canCancel && (
          <button
            type="button"
            className="ride-cancel-button"
            onClick={() => handleCancelRide(ride)}
            disabled={cancelingRideId !== null}
          >
            {isCanceling ? (
              <>
                <LoaderCircle size={16} className="ride-spin" />
                Cancelling...
              </>
            ) : (
              <>
                <XCircle size={16} />
                Cancel ride
              </>
            )}
          </button>
        )}
      </article>
    );
  };

  const handleManualRefresh = () => {
    fetchRides();
  };

  return (
    <div className="rider-dashboard">
      <header className="rider-topbar">
        <a href="/" className="rider-brand">
          <span className="rider-brand-icon">
            <CarFront size={24} />
          </span>

          <span>
            ride<span>flow</span>
          </span>
        </a>

        <div className="rider-topbar-right">
          <NotificationCenter
            user={user}
            refreshSignal={notificationSignal}
            onNotificationClick={handleNotificationClick}
          />

          <div className="rider-profile">
            <div className="rider-avatar">
              {user?.name?.charAt(0)?.toUpperCase() || "R"}
            </div>

            <div>
              <strong>{user?.name || "Rider"}</strong>
              <small>Rider account</small>
            </div>
          </div>

          <button className="rider-logout" onClick={onLogout}>
            <LogOut size={17} />
            <span>Logout</span>
          </button>
        </div>
      </header>

      <main className="rider-main">
        <section className="rider-welcome">
          <div>
            <span className="rider-eyebrow">RIDER DASHBOARD</span>

            <h1>
              Hello, {user?.name?.split(" ")[0] || "there"}!
            </h1>

            <p>Where would you like to go today?</p>
          </div>

          <div className="rider-welcome-icon">
            <CarFront size={38} />
          </div>
        </section>

        <section className="rider-stats">
          <article className="rider-stat-card">
            <div className="rider-stat-icon">
              <Route size={21} />
            </div>

            <div>
              <span>Total rides</span>
              <strong>{rides.length}</strong>
            </div>
          </article>

          <article className="rider-stat-card">
            <div className="rider-stat-icon">
              <Clock3 size={21} />
            </div>

            <div>
              <span>Active rides</span>
              <strong>{activeRides}</strong>
            </div>
          </article>

          <article className="rider-stat-card">
            <div className="rider-stat-icon">
              <CheckCircle2 size={21} />
            </div>

            <div>
              <span>Completed rides</span>
              <strong>{completedRides}</strong>
            </div>
          </article>

          <article className="rider-stat-card">
            <div className="rider-stat-icon">
              <CalendarDays size={21} />
            </div>

            <div>
              <span>Awaiting driver</span>
              <strong>{requestedRides}</strong>
            </div>
          </article>
        </section>

        {/* Live driver tracking for active rides */}
        <RiderLiveTracking
          rides={rides}
          riderId={user?.userId}
        />

        <div className="rider-content-grid">
          <section className="booking-card">
            <div className="rider-card-heading">
              <div>
                <span className="rider-eyebrow">BOOK A RIDE</span>

                <h2>Plan your journey.</h2>

                <p>
                  Select your pickup and destination on the map.
                </p>
              </div>

              <div className="booking-heading-icon">
                <Navigation size={23} />
              </div>
            </div>

            {error && (
              <div className="rider-alert rider-alert-error">
                {error}
              </div>
            )}

            {success && (
              <div className="rider-alert rider-alert-success">
                {success}
              </div>
            )}

            <RideLocationPicker
              onRouteChange={handleRouteChange}
              resetKey={mapResetKey}
            />

            <div className="vehicle-type-section">
              <span className="booking-type-label">Vehicle type</span>
              <div
                className="vehicle-type-grid"
                role="radiogroup"
                aria-label="Vehicle type"
              >
                {vehicleRates.map((rate) => {
                  const selected = vehicleType === rate.vehicleType;
                  return (
                    <button
                      key={rate.vehicleType}
                      type="button"
                      role="radio"
                      aria-checked={selected}
                      className={`vehicle-type-option ${
                        selected ? "active" : ""
                      }`}
                      onClick={() => {
                        setVehicleType(rate.vehicleType);
                        setError("");
                      }}
                    >
                      <div className="vehicle-type-header">
                        <CarFront size={16} />
                        <strong>{rate.vehicleLabel || rate.vehicleType}</strong>
                      </div>
                      <small>
                        {formatCurrency(rate.baseFare)} base +{" "}
                        {formatCurrency(rate.ratePerKm)}/km
                        {Number(rate.ratePerMinute) > 0
                          ? ` + ${formatCurrency(rate.ratePerMinute)}/min`
                          : ""}
                      </small>
                    </button>
                  );
                })}
              </div>
            </div>

            <div className="booking-type-section">
              <span className="booking-type-label">Booking type</span>
              <div
                className="booking-type-selector"
                role="radiogroup"
                aria-label="Booking type"
              >
                <button
                  type="button"
                  role="radio"
                  aria-checked={bookingType === "NOW"}
                  className={`booking-type-option ${
                    bookingType === "NOW" ? "active" : ""
                  }`}
                  onClick={() => {
                    setBookingType("NOW");
                    setError("");
                  }}
                >
                  <Navigation size={16} />
                  <div>
                    <strong>Ride Now</strong>
                    <span>Immediate pickup</span>
                  </div>
                </button>

                <button
                  type="button"
                  role="radio"
                  aria-checked={bookingType === "SCHEDULED"}
                  className={`booking-type-option ${
                    bookingType === "SCHEDULED" ? "active" : ""
                  }`}
                  onClick={() => {
                    setBookingType("SCHEDULED");
                    setError("");
                  }}
                >
                  <CalendarDays size={16} />
                  <div>
                    <strong>Schedule Ride</strong>
                    <span>Choose date & time</span>
                  </div>
                </button>
              </div>

              {bookingType === "SCHEDULED" && (
                <div className="schedule-datetime-grid">
                  <div className="schedule-input-group">
                    <label htmlFor="scheduledDate">Pickup date</label>
                    <input
                      id="scheduledDate"
                      type="date"
                      min={todayLocalDate}
                      value={scheduledDate}
                      onChange={(event) => {
                        setScheduledDate(event.target.value);
                        setError("");
                      }}
                      required
                    />
                  </div>

                  <div className="schedule-input-group">
                    <label htmlFor="scheduledTime">Pickup time</label>
                    <input
                      id="scheduledTime"
                      type="time"
                      min={minLocalTime}
                      value={scheduledTime}
                      onChange={(event) => {
                        setScheduledTime(event.target.value);
                        setError("");
                      }}
                      required
                    />
                  </div>
                </div>
              )}
            </div>

            <div className="rider-selected-route">
              <div className="rider-selected-location">
                <MapPin size={17} />

                <div>
                  <strong>Selected pickup</strong>
                  <span>
                    {pickupLocation || "Not selected yet"}
                  </span>
                </div>
              </div>

              <div className="rider-selected-location">
                <Navigation size={17} />

                <div>
                  <strong>Selected destination</strong>
                  <span>
                    {dropLocation || "Not selected yet"}
                  </span>
                </div>
              </div>

              <div className="rider-selected-location">
                <Route size={17} />

                <div>
                  <strong>Driving distance &amp; time</strong>
                  <span>
                    {distanceKm
                      ? `${distanceKm} km${
                          durationMinutes > 0
                            ? ` · ~${Math.max(1, Math.round(durationMinutes))} min`
                            : ""
                        }`
                      : "Waiting for route"}
                  </span>
                </div>
              </div>
            </div>

            <form onSubmit={handleFareEstimate}>
              <button
                type="submit"
                className="rider-estimate-button"
                disabled={
                  loadingFare ||
                  booking ||
                  !pickupLocation ||
                  !dropLocation ||
                  !distanceKm
                }
              >
                {loadingFare
                  ? "Calculating estimate..."
                  : fare
                    ? "Refresh fare estimate"
                    : "Calculate estimated fare"}

                {!loadingFare && <ArrowRight size={18} />}
              </button>
            </form>

            {fare && (
              <div className="fare-result">
                <div className="fare-result-heading">
                  <div>
                    <span>ESTIMATED FARE (UNTIL COMPLETED)</span>

                    <strong>
                      {formatCurrency(fare.totalFare)}
                    </strong>
                  </div>

                  <Wallet size={25} />
                </div>

                <FareBreakdownSummary breakdown={fare} isFinal={false} />

                <button
                  type="button"
                  className="rider-book-button"
                  onClick={handleBookRide}
                  disabled={booking}
                >
                  {booking
                    ? bookingType === "SCHEDULED"
                      ? "Scheduling your ride..."
                      : "Booking your ride..."
                    : bookingType === "SCHEDULED"
                      ? "Confirm and schedule ride"
                      : "Confirm and book ride"}

                  {!booking && <ArrowRight size={18} />}
                </button>
              </div>
            )}

            <p className="fare-disclaimer">
              Fare is an estimate based on the driving distance
              calculated from your selected map locations.
              Readable pickup and destination addresses are saved
              whenever address lookup is available.
            </p>
          </section>

          <section className="ride-history-card">
            <div className="ride-history-heading">
              <div>
                <span className="rider-eyebrow">YOUR ACTIVITY</span>

                <h2>Recent rides</h2>

                <small className="ride-auto-refresh-label">
                  Auto-refresh every 15 seconds
                </small>
              </div>

              <button
                className="ride-refresh-button"
                onClick={handleManualRefresh}
                disabled={loadingRides}
                aria-label="Refresh ride history"
                title="Refresh ride history"
              >
                <RefreshCw
                  size={17}
                  className={loadingRides ? "ride-spin" : ""}
                />
              </button>
            </div>

            {loadingRides ? (
              <div className="ride-empty-state">
                <LoaderCircle size={28} className="ride-spin" />
                <p>Loading your rides...</p>
              </div>
            ) : rides.length === 0 ? (
              <div className="ride-empty-state">
                <div className="ride-empty-icon">
                  <CarFront size={30} />
                </div>

                <h3>No rides yet</h3>
                <p>Your booked rides will appear here.</p>
              </div>
            ) : (
              <div className="ride-sections">
                <div className="ride-section-block">
                  <div className="ride-section-header">
                    <h3>Scheduled rides</h3>
                    <span>{scheduledRidesList.length}</span>
                  </div>

                  {scheduledRidesList.length === 0 ? (
                    <p className="ride-section-empty">
                      No scheduled rides yet.
                    </p>
                  ) : (
                    <div className="ride-list">
                      {scheduledRidesList.map(renderRideItem)}
                    </div>
                  )}
                </div>

                <div className="ride-section-block">
                  <div className="ride-section-header">
                    <h3>Immediate rides</h3>
                    <span>{immediateRidesList.length}</span>
                  </div>

                  {immediateRidesList.length === 0 ? (
                    <p className="ride-section-empty">
                      No immediate rides yet.
                    </p>
                  ) : (
                    <div className="ride-list">
                      {immediateRidesList.map(renderRideItem)}
                    </div>
                  )}
                </div>
              </div>
            )}
          </section>
        </div>
      </main>
    </div>
  );
}

export default RiderDashboard;
