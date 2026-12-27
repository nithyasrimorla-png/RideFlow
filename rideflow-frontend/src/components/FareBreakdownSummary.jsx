function formatInr(amount) {
  return new Intl.NumberFormat("en-IN", {
    style: "currency",
    currency: "INR",
    maximumFractionDigits: 2,
  }).format(Number(amount || 0));
}

export default function FareBreakdownSummary({
  breakdown,
  isFinal = false,
  compact = false,
}) {
  if (!breakdown) return null;

  const hasTimeCharge =
    Number(breakdown.ratePerMinute) > 0 || Number(breakdown.timeFare) > 0;
  const hasMinAdjustment = Number(breakdown.minimumFareAdjustment) > 0;

  return (
    <div
      className={`fare-breakdown-card ${compact ? "fare-breakdown-compact" : ""}`}
    >
      <div className="fare-breakdown-list">
        <div className="fare-breakdown-row">
          <span>
            Vehicle ({breakdown.vehicleLabel || breakdown.vehicleType || "Standard"})
          </span>
          <strong>
            {breakdown.distanceKm} km
            {Number(breakdown.durationMinutes) > 0
              ? ` · ${Number(breakdown.durationMinutes).toFixed(1)} min`
              : ""}
          </strong>
        </div>

        <div className="fare-breakdown-row">
          <span>Base fare</span>
          <strong>{formatInr(breakdown.baseFare)}</strong>
        </div>

        <div className="fare-breakdown-row">
          <span>
            Distance charge
            {Number(breakdown.ratePerKm) > 0
              ? ` (${breakdown.distanceKm} km × ${formatInr(breakdown.ratePerKm)})`
              : ""}
          </span>
          <strong>{formatInr(breakdown.distanceFare)}</strong>
        </div>

        {hasTimeCharge && (
          <div className="fare-breakdown-row">
            <span>
              Time charge
              {Number(breakdown.ratePerMinute) > 0
                ? ` (${Number(breakdown.durationMinutes || 0).toFixed(1)} min × ${formatInr(breakdown.ratePerMinute)})`
                : ""}
            </span>
            <strong>{formatInr(breakdown.timeFare)}</strong>
          </div>
        )}

        {hasMinAdjustment && (
          <div className="fare-breakdown-row">
            <span>Minimum fare adjustment</span>
            <strong>{formatInr(breakdown.minimumFareAdjustment)}</strong>
          </div>
        )}

        <div className="fare-breakdown-row fare-breakdown-total">
          <span>{isFinal ? "Final total" : "Estimated total"}</span>
          <strong>{formatInr(breakdown.totalFare)}</strong>
        </div>
      </div>
    </div>
  );
}
