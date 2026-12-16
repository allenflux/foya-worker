package com.foya.worker.reporting;

import com.foya.worker.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** Shared read model for the HTTP report, Telegram message and AI input. */
public final class DailyReports {
    private final StatsService stats;
    private final ReportService reports = new ReportService();
    private final ConfigStore configs;

    public DailyReports(StatsService stats, ConfigStore configs) {
        this.stats = stats;
        this.configs = configs;
    }

    public static final class MissingCacheException extends IOException {
        public MissingCacheException(String message) { super(message); }
    }

    public LocalDate endDate(String value) {
        AppConfig config = configs.snapshot();
        LocalDate yesterday = LocalDate.now(ZoneId.of(config.timezone)).minusDays(1);
        if (value == null || value.isBlank()) return yesterday;
        try {
            LocalDate result = LocalDate.parse(value);
            if (result.isAfter(yesterday)) throw new IllegalArgumentException("只能统计已结束的完整日期，最晚为昨天。");
            return result;
        } catch (DateTimeException e) { throw new IllegalArgumentException("日期格式应为 YYYY-MM-DD。"); }
    }
    public ReportService.Report report(AppConfig config, LocalDate endDate) throws IOException {
        List<DailyStats> cached = stats.availableCachedDays(config, endDate, config.reportDays);
        if (cached.size() != config.reportDays || !cached.getFirst().date.equals(endDate.toString()))
            throw new MissingCacheException("缺少统计缓存，请先点击“刷新统计”补齐最近 " + config.reportDays + " 天。");
        return reports.build(config, cached);
    }
    public Map<String,Object> reportResponse(LocalDate endDate) throws IOException {
        return response(report(configs.snapshot(), endDate));
    }
    public static Map<String,Object> response(ReportService.Report report) {
        Map<String,Object> result = new LinkedHashMap<>();
        boolean workflowPricing = report.amountEstimate() != null;
        result.put("text", report.text()); result.put("startDate", report.startDate()); result.put("endDate", report.endDate());
        result.put("days", report.daily().stream().map(d -> {
            Map<String,Object> day = new LinkedHashMap<>();
            day.put("date", d.date); day.put("count", d.totalCount);
            var estimate = report.dailyAmountEstimates().get(d.date);
            day.put("fee", completeAmount(report.amountsEnabled(), d.totalFee, d.missingFeeCount, estimate));
            if (estimate != null) day.put("amountEstimate", estimate);
            day.put("missingFeeCount", d.missingFeeCount);
            return day;
        }).toList());
        result.put("channels", rankings(report.channels(), report.amountsEnabled())); result.put("workflows", rankings(report.workflows(), report.amountsEnabled()));
        result.put("totalCount", report.daily().stream().mapToLong(d -> d.totalCount).sum());
        var latest = report.daily().getFirst();
        var latestEstimate = report.dailyAmountEstimates().get(latest.date);
        var totalFee = completeAmount(report.amountsEnabled(),
                report.daily().stream().map(d -> d.totalFee).reduce(BigDecimal.ZERO, BigDecimal::add),
                report.missingFeeCount(), report.amountEstimate());
        var latestFee = completeAmount(report.amountsEnabled(), latest.totalFee, latest.missingFeeCount, latestEstimate);
        result.put("totalFee", totalFee);
        result.put("latestCount", latest.totalCount);
        result.put("latestFee", latestFee);
        result.put("feeComplete", totalFee != null);
        result.put("latestFeeComplete", latestFee != null);
        result.put("amountsEnabled", report.amountsEnabled());
        result.put("amountSource", workflowPricing ? WorkflowPricing.AMOUNT_SOURCE : report.amountsEnabled() ? "task_type_price" : "disabled");
        if (workflowPricing) {
            result.put("amountEstimate", report.amountEstimate());
            result.put("latestAmountEstimate", latestEstimate);
            result.put("amountCurrency", WorkflowPricing.CURRENCY);
            result.put("amountPriceDate", report.amountPriceDate());
        }
        result.put("missingFeeCount", report.missingFeeCount());
        result.put("channelsBy", report.channelsBy());
        return result;
    }
    private static BigDecimal completeAmount(boolean amountsEnabled, BigDecimal fee, long missingFeeCount,
                                             WorkflowPricing.Estimate estimate) {
        if (estimate != null) return estimate.exactFee();
        return amountsEnabled && missingFeeCount == 0 ? fee : null;
    }
    public static List<Map<String,Object>> rankings(List<ReportService.Ranking> rows, boolean amountsEnabled) {
        return rows.stream().map(r -> {
            Map<String,Object> row = new LinkedHashMap<>();
            row.put("key", r.name()); row.put("name", r.name()); row.put("count", r.count());
            row.put("fee", completeAmount(amountsEnabled, r.fee(), r.missingFeeCount(), r.amountEstimate()));
            if (r.amountEstimate() != null) row.put("amountEstimate", r.amountEstimate());
            row.put("share", r.percent()); row.put("missingFeeCount", r.missingFeeCount());
            return row;
        }).toList();
    }
}
