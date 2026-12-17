package com.seatwise.prediction;

import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Runtime prediction knobs; the read-only account is separate from the app account. */
@Component
@ConfigurationProperties(prefix = "seatwise.prediction")
public class PredictionProperties {

    private boolean enabled = true;
    private long intervalMs = 900_000;
    private long initialDelayMs = 20_000;
    private int lookaheadSlots = 4;
    private int maxAgeMinutes = 120;
    private String modelDir = "../ml/artifacts";
    private String calendarDir = "../ml/data/external";
    private String readonlyUrl = "jdbc:mysql://localhost:3306/seatwise";
    private String readonlyUsername = "seatwise_ro";
    private String readonlyPassword = "";
    private double driftMaeThreshold = 0.10;
    private double driftShareShiftPp = 10.0;
    private int driftPortStaleDays = 7;
    private Map<String, Integer> walkingMinutes = new HashMap<>();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getIntervalMs() {
        return intervalMs;
    }

    public void setIntervalMs(long intervalMs) {
        this.intervalMs = intervalMs;
    }

    public long getInitialDelayMs() {
        return initialDelayMs;
    }

    public void setInitialDelayMs(long initialDelayMs) {
        this.initialDelayMs = initialDelayMs;
    }

    public int getLookaheadSlots() {
        return lookaheadSlots;
    }

    public void setLookaheadSlots(int lookaheadSlots) {
        this.lookaheadSlots = lookaheadSlots;
    }

    public int getMaxAgeMinutes() {
        return maxAgeMinutes;
    }

    public void setMaxAgeMinutes(int maxAgeMinutes) {
        this.maxAgeMinutes = maxAgeMinutes;
    }

    public String getModelDir() {
        return modelDir;
    }

    public void setModelDir(String modelDir) {
        this.modelDir = modelDir;
    }

    public String getCalendarDir() {
        return calendarDir;
    }

    public void setCalendarDir(String calendarDir) {
        this.calendarDir = calendarDir;
    }

    public String getReadonlyUrl() {
        return readonlyUrl;
    }

    public void setReadonlyUrl(String readonlyUrl) {
        this.readonlyUrl = readonlyUrl;
    }

    public String getReadonlyUsername() {
        return readonlyUsername;
    }

    public void setReadonlyUsername(String readonlyUsername) {
        this.readonlyUsername = readonlyUsername;
    }

    public String getReadonlyPassword() {
        return readonlyPassword;
    }

    public void setReadonlyPassword(String readonlyPassword) {
        this.readonlyPassword = readonlyPassword;
    }

    public double getDriftMaeThreshold() {
        return driftMaeThreshold;
    }

    public void setDriftMaeThreshold(double driftMaeThreshold) {
        this.driftMaeThreshold = driftMaeThreshold;
    }

    public double getDriftShareShiftPp() {
        return driftShareShiftPp;
    }

    public void setDriftShareShiftPp(double driftShareShiftPp) {
        this.driftShareShiftPp = driftShareShiftPp;
    }

    public int getDriftPortStaleDays() {
        return driftPortStaleDays;
    }

    public void setDriftPortStaleDays(int driftPortStaleDays) {
        this.driftPortStaleDays = driftPortStaleDays;
    }

    public Map<String, Integer> getWalkingMinutes() {
        return walkingMinutes;
    }

    public void setWalkingMinutes(Map<String, Integer> walkingMinutes) {
        this.walkingMinutes = walkingMinutes;
    }
}
