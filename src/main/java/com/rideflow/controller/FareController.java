package com.rideflow.controller;

import com.rideflow.service.FareService;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/fares")
@CrossOrigin(origins = "*")
public class FareController {

    private final FareService fareService;

    public FareController(FareService fareService) {
        this.fareService = fareService;
    }

    // Return supported vehicle types and rate cards
    @GetMapping("/rates")
    public ResponseEntity<List<Map<String, Object>>> getVehicleRates() {
        return ResponseEntity.ok(fareService.getSupportedVehicleRates());
    }

    // Calculate estimated ride fare and itemized breakdown
    @PostMapping("/calculate")
    public ResponseEntity<?> calculateFare(
            @RequestBody(required = false) Map<String, Object> request) {

        if (request == null || request.get("distanceKm") == null) {
            return ResponseEntity.badRequest()
                    .body(Map.of(
                            "message",
                            "Distance is required"
                    ));
        }

        try {
            double distanceKm = Double.parseDouble(request.get("distanceKm").toString());

            double durationMinutes = 0.0;
            if (request.get("durationMinutes") != null) {
                durationMinutes = Double.parseDouble(request.get("durationMinutes").toString());
            }

            FareService.VehicleType vehicleType = request.get("vehicleType") != null
                    ? FareService.VehicleType.fromValue(request.get("vehicleType").toString())
                    : FareService.VehicleType.STANDARD;

            Map<String, Object> fareDetails =
                    fareService.calculateFare(distanceKm, durationMinutes, vehicleType);

            return ResponseEntity.ok(fareDetails);

        } catch (NumberFormatException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of(
                            "message",
                            "Distance and duration must be valid numbers"
                    ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of(
                            "message",
                            e.getMessage()
                    ));
        }
    }
}
