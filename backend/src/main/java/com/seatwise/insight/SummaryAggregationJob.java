package com.seatwise.insight;

import java.time.LocalDate;
import java.time.ZoneOffset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 周期刷新汇总表；测试环境用 seatwise.insight.aggregation.enabled=false 关闭。 */
@Component
@ConditionalOnProperty(name = "seatwise.insight.aggregation.enabled",
        havingValue = "true", matchIfMissing = true)
public class SummaryAggregationJob {

    private static final Logger log = LoggerFactory.getLogger(SummaryAggregationJob.class);

    private final SummaryAggregationService service;

    public SummaryAggregationJob(SummaryAggregationService service) {
        this.service = service;
    }

    @Scheduled(initialDelayString = "5000",
            fixedDelayString = "${seatwise.insight.aggregation-delay-ms:30000}")
    public void refresh() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        try {
            service.aggregate(today.minusDays(1), today.plusDays(1));
        } catch (DataAccessException ex) {
            log.warn("summary aggregation skipped: {}", ex.getMostSpecificCause().getMessage());
        }
    }
}
