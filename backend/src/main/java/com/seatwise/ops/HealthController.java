package com.seatwise.ops;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Public health view used by demos and degradation drills. */
@RestController
@RequestMapping("/api/v1")
public class HealthController {

    private final FeatureFlagService flags;

    public HealthController(FeatureFlagService flags) {
        this.flags = flags;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        FeatureFlagService.Snapshot snapshot = flags.snapshot();
        List<String> degraded = new ArrayList<>();
        if (!snapshot.prediction()) {
            degraded.add("PREDICTION_DISABLED");
        }
        if (!snapshot.waitlist()) {
            degraded.add("WAITLIST_DISABLED");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", degraded.isEmpty() ? "UP" : "DEGRADED");
        body.put("degraded", degraded);
        body.put("flags", flags.view(snapshot));
        return body;
    }
}
