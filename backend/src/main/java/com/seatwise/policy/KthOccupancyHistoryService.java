package com.seatwise.policy;

import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * Application-service boundary for the KTH demo occupancy history used by the
 * long-horizon prediction path.
 */
@Service
public class KthOccupancyHistoryService {

    private final SimulationHistoryRepository history;

    public KthOccupancyHistoryService(SimulationHistoryRepository history) {
        this.history = history;
    }

    public List<SimulationHistoryRepository.KthObservation> baseline(
            String zoneId, LocalDate from, LocalDate toExclusive) {
        return history.kthOccupancy(zoneId, from, toExclusive);
    }
}
