package com.foya.worker;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

public final class ReportService {
    private static final DateTimeFormatter MD = DateTimeFormatter.ofPattern("MM/dd");
    public record Ranking(String name, long count, BigDecimal fee, BigDecimal percent, long missingFeeCount,
                          WorkflowPricing.Estimate amountEstimate) {
        public Ranking(String name, long count, BigDecimal fee, BigDecimal percent) { this(name, count, fee, percent, 0); }
        public Ranking(String name, long count, BigDecimal fee, BigDecimal percent, long missingFeeCount) {
            this(name, count, fee, percent, missingFeeCount, null);
        }
    }
    public record Report(String startDate, String endDate, int days, String text, List<DailyStats> daily,
                         List<Ranking> channels, List<Ranking> workflows, String channelsBy, long missingFeeCount,
                         boolean amountsEnabled, WorkflowPricing.Estimate amountEstimate,
                         Map<String, WorkflowPricing.Estimate> dailyAmountEstimates, String amountPriceDate) {
        public Report(String startDate, String endDate, int days, String text, List<DailyStats> daily, List<Ranking> channels, List<Ranking> workflows) {
            this(startDate, endDate, days, text, daily, channels, workflows, "fee", 0, true);
        }
        public Report(String startDate, String endDate, int days, String text, List<DailyStats> daily, List<Ranking> channels, List<Ranking> workflows, String channelsBy, long missingFeeCount) {
            this(startDate, endDate, days, text, daily, channels, workflows, channelsBy, missingFeeCount, true);
        }
        public Report(String startDate, String endDate, int days, String text, List<DailyStats> daily,
                      List<Ranking> channels, List<Ranking> workflows, String channelsBy, long missingFeeCount,
                      boolean amountsEnabled) {
            this(startDate, endDate, days, text, daily, channels, workflows, channelsBy, missingFeeCount,
                    amountsEnabled, null, Map.of(), "");
        }
    }
    private static class Sum {
        long count;
        long missingFeeCount;
        BigDecimal fee = BigDecimal.ZERO;
        WorkflowPricing.Estimate estimate;

        void add(DailyStats.Bucket bucket, WorkflowPricing.Estimate bucketEstimate) {
            count += bucket.count();
            fee = fee.add(bucket.fee());
            missingFeeCount += bucket.missingFeeCount();
            if (bucketEstimate != null) estimate = estimate == null ? bucketEstimate : estimate.plus(bucketEstimate);
        }
    }

    private record PricedDay(DailyStats stats, WorkflowPricing.Estimate estimate, List<WorkflowPricing.Estimate> bucketEstimates) {}

    /** A missing raw workflow name remains separate from a known workflow with the same display label. */
    private record WorkflowKey(String value, boolean rawWorkflowName) {}

    public Report build(AppConfig config, List<DailyStats> supplied) {
        if (supplied == null || supplied.isEmpty()) throw new IllegalArgumentException("尚无缓存，请先拉取完整统计日期");
        boolean amountsEnabled = config.amountsEnabled;
        boolean workflowPricing = amountsEnabled && config.workflowPriceRules != null && !config.workflowPriceRules.isEmpty();
        List<PricedDay> pricedDays = supplied.stream().sorted(Comparator.comparing((DailyStats d) -> d.date).reversed())
                .map(day -> reportDay(config, day, workflowPricing)).toList();
        List<DailyStats> days = pricedDays.stream().map(PricedDay::stats).toList();
        if (days.size() != config.reportDays) throw new IllegalArgumentException("报表需要连续 " + config.reportDays + " 天完整缓存，当前仅 " + days.size() + " 天");
        LocalDate end = LocalDate.parse(days.getFirst().date);
        for (int i = 0; i < days.size(); i++) if (!days.get(i).date.equals(end.minusDays(i).toString()))
            throw new IllegalArgumentException("报表日期不连续，请先补拉缺失日期");
        DailyStats latest = days.getFirst();
        WorkflowPricing.Estimate latestEstimate = pricedDays.getFirst().estimate();
        boolean rankByFee = workflowPricing ? latestEstimate.exactFee() != null : amountsEnabled && latest.missingFeeCount == 0;
        Map<String, Sum> channels = new HashMap<>();
        Map<WorkflowKey, Sum> workflows = new HashMap<>();
        for (int i = 0; i < latest.buckets.size(); i++) {
            DailyStats.Bucket bucket = latest.buckets.get(i);
            WorkflowPricing.Estimate estimate = workflowPricing ? pricedDays.getFirst().bucketEstimates().get(i) : null;
            // Aggregate by raw keys first. Two channels sharing a display name remain distinct.
            channels.computeIfAbsent(bucket.hashKey(), ignored -> new Sum()).add(bucket, estimate);
            workflows.computeIfAbsent(workflowKey(bucket, workflowPricing), ignored -> new Sum()).add(bucket, estimate);
        }
        Comparator<Map.Entry<String, Sum>> channelOrder = rankByFee
                ? Comparator.<Map.Entry<String, Sum>, BigDecimal>comparing(e -> e.getValue().fee).reversed()
                : Comparator.<Map.Entry<String, Sum>>comparingLong(e -> e.getValue().count).reversed();
        List<Ranking> channelRanking = channels.entrySet().stream()
                .sorted(channelOrder.thenComparing(Map.Entry::getKey))
                .map(e -> new Ranking(channelName(e.getKey(), config), e.getValue().count, e.getValue().fee,
                        rankByFee ? percent(e.getValue().fee, latest.totalFee)
                                : percent(BigDecimal.valueOf(e.getValue().count), BigDecimal.valueOf(latest.totalCount)),
                        e.getValue().missingFeeCount, e.getValue().estimate)).toList();
        List<Ranking> workflowRanking = workflows.entrySet().stream()
                .sorted(Comparator.<Map.Entry<WorkflowKey, Sum>>comparingLong(e -> e.getValue().count).reversed()
                        .thenComparing(e -> e.getKey().value()).thenComparing(e -> e.getKey().rawWorkflowName()))
                .map(e -> new Ranking(workflowName(e.getKey(), config), e.getValue().count, e.getValue().fee,
                        percent(BigDecimal.valueOf(e.getValue().count), BigDecimal.valueOf(latest.totalCount)),
                        e.getValue().missingFeeCount, e.getValue().estimate)).toList();
        LocalDate first = end.minusDays(days.size() - 1L);
        String amountHeading = workflowPricing ? "预估金额（元）" : "金额";
        StringBuilder text = new StringBuilder("AIAPI 日统计｜").append(first.format(MD)).append('–').append(end.format(MD))
                .append('（').append(days.size()).append("天）\n【每日】日期｜单数｜").append(amountHeading).append('\n');
        for (PricedDay pricedDay : pricedDays) {
            DailyStats d = pricedDay.stats();
            text.append(LocalDate.parse(d.date).format(MD)).append('｜').append(number(d.totalCount))
                    .append('｜').append(amount(d.totalFee, d.missingFeeCount, amountsEnabled, pricedDay.estimate())).append('\n');
        }
        text.append("【渠道TOP10】").append(end.format(MD)).append(rankByFee ? " 按金额降序：渠道｜单数｜" : " 按单数降序：渠道｜单数｜")
                .append(amountHeading).append(rankByFee ? "｜占比\n" : "｜单数占比\n");
        for (int i = 0; i < Math.min(10, channelRanking.size()); i++) {
            Ranking r = channelRanking.get(i);
            text.append(i + 1).append(". ").append(clean(r.name())).append('｜').append(number(r.count()))
                    .append('｜').append(amount(r.fee(), r.missingFeeCount(), amountsEnabled, r.amountEstimate()))
                    .append('｜').append(r.percent().toPlainString()).append("%\n");
        }
        if (channelRanking.size() > 10) {
            List<Ranking> rest = channelRanking.subList(10, channelRanking.size());
            long count = rest.stream().mapToLong(Ranking::count).sum();
            BigDecimal fee = rest.stream().map(Ranking::fee).reduce(BigDecimal.ZERO, BigDecimal::add);
            long missingFeeCount = rest.stream().mapToLong(Ranking::missingFeeCount).sum();
            text.append("其他渠道（").append(rest.size()).append("）｜").append(number(count)).append('｜')
                    .append(amount(fee, missingFeeCount, amountsEnabled, workflowPricing ? sumEstimates(rest) : null))
                    .append('｜').append((rankByFee ? percent(fee, latest.totalFee)
                            : percent(BigDecimal.valueOf(count), BigDecimal.valueOf(latest.totalCount))).toPlainString()).append("%\n");
        }
        text.append("【工作流 TOP10】").append(end.format(MD)).append("：工作流｜单数｜占比");
        if (workflowPricing) text.append('｜').append(amountHeading);
        text.append('\n');
        for (int i = 0; i < Math.min(10, workflowRanking.size()); i++) {
            Ranking r = workflowRanking.get(i);
            text.append(i + 1).append(". ").append(clean(r.name())).append('｜').append(number(r.count()))
                    .append('｜').append(r.percent().toPlainString()).append('%');
            if (workflowPricing) text.append('｜').append(formatEstimate(r.amountEstimate()));
            text.append('\n');
        }
        if (workflowRanking.size() > 10) {
            List<Ranking> rest = workflowRanking.subList(10, workflowRanking.size());
            long count = rest.stream().mapToLong(Ranking::count).sum();
            text.append("其余 ").append(rest.size()).append(" 项合计｜").append(number(count)).append('｜')
                    .append(percent(BigDecimal.valueOf(count), BigDecimal.valueOf(latest.totalCount)).toPlainString()).append('%');
            if (workflowPricing) text.append('｜').append(formatEstimate(sumEstimates(rest)));
            text.append('\n');
        }
        long missingFeeCount = days.stream().mapToLong(day -> day.missingFeeCount).sum();
        WorkflowPricing.Estimate totalEstimate = null;
        Map<String, WorkflowPricing.Estimate> dailyEstimates = new LinkedHashMap<>();
        if (!amountsEnabled) text.append("金额暂未统计，渠道按单数排名。\n");
        else if (workflowPricing) {
            totalEstimate = WorkflowPricing.Estimate.unavailable(0);
            for (PricedDay day : pricedDays) {
                dailyEstimates.put(day.stats().date, day.estimate());
                totalEstimate = totalEstimate.plus(day.estimate());
            }
            text.append("区间预估合计（元）：").append(formatEstimate(totalEstimate)).append('\n');
            text.append("按 Workflow name 和已记录的计费用量预估（人民币）");
            if (!config.workflowPriceDate.isBlank()) text.append(" · 价格表 ").append(config.workflowPriceDate);
            text.append('\n');
            if (missingFeeCount > 0) text.append(number(missingFeeCount)).append(" 单缺少适用价格或计费用量。\n");
            if (totalEstimate.low() != null && totalEstimate.low().compareTo(totalEstimate.high()) != 0)
                text.append("档位未知的任务按可用档位的最低与最高价显示区间。\n");
        }
        else {
            text.append("金额按 task_type 单价映射计算\n");
            if (missingFeeCount > 0) text.append("有").append(number(missingFeeCount)).append("单未配置单价，相关金额未统计；单数统计正常\n");
        }
        return new Report(first.toString(), end.toString(), days.size(), text.toString().stripTrailing(), days,
                channelRanking, workflowRanking, rankByFee ? "fee" : "count", missingFeeCount, amountsEnabled,
                totalEstimate, Map.copyOf(dailyEstimates), workflowPricing ? config.workflowPriceDate : "");
    }

    /** Build an isolated view; persisted source aggregates are never priced or modified in place. */
    private static PricedDay reportDay(AppConfig config, DailyStats source, boolean workflowPricing) {
        DailyStats view = new DailyStats();
        view.schemaVersion = source.schemaVersion;
        view.date = source.date; view.timezone = source.timezone; view.fetchedAt = source.fetchedAt;
        view.sourceFingerprint = source.sourceFingerprint; view.requestCount = source.requestCount;
        view.totalCount = source.totalCount;
        view.feeWarnings = source.feeWarnings == null ? new ArrayList<>() : new ArrayList<>(source.feeWarnings);
        if (!config.amountsEnabled) {
            view.totalFee = source.totalFee; view.missingFeeCount = source.missingFeeCount;
            view.buckets.addAll(source.buckets);
            return new PricedDay(view, null, List.of());
        }
        WorkflowPricing.Estimate dailyEstimate = workflowPricing ? WorkflowPricing.Estimate.unavailable(0) : null;
        List<WorkflowPricing.Estimate> bucketEstimates = workflowPricing ? new ArrayList<>(source.buckets.size()) : List.of();
        for (DailyStats.Bucket bucket : source.buckets) {
            BigDecimal fee;
            long missing;
            if (workflowPricing) {
                WorkflowPricing.Estimate estimate = WorkflowPricing.estimate(bucket, config.workflowPriceRules);
                dailyEstimate = dailyEstimate.plus(estimate);
                bucketEstimates.add(estimate);
                fee = estimate.low() == null ? BigDecimal.ZERO : estimate.low();
                missing = bucket.count() - estimate.pricedCount();
            } else {
                BigDecimal price = bucket.taskType().isBlank() || config.taskTypePrices == null
                        ? null : config.taskTypePrices.get(bucket.taskType());
                if (price != null && price.signum() < 0) throw new IllegalArgumentException("工作流单价不能为负数");
                fee = price == null ? BigDecimal.ZERO : price.multiply(BigDecimal.valueOf(bucket.count()));
                missing = price == null ? bucket.count() : 0;
            }
            view.buckets.add(new DailyStats.Bucket(bucket.hashKey(), bucket.taskType(), bucket.count(), fee, missing, bucket.billing()));
            view.totalFee = view.totalFee.add(fee);
            view.missingFeeCount += missing;
        }
        return new PricedDay(view, dailyEstimate, bucketEstimates);
    }

    private static String channelName(String key, AppConfig config) {
        if (config.channelNames != null && config.channelNames.containsKey(key)) return config.channelNames.get(key);
        return key.isBlank() ? "未分類" : key;
    }
    private static WorkflowKey workflowKey(DailyStats.Bucket bucket, boolean workflowPricing) {
        if (workflowPricing && bucket.billing() != null && !bucket.billing().workflowName().isBlank()) {
            return new WorkflowKey(bucket.billing().workflowName(), true);
        }
        return new WorkflowKey(bucket.taskType(), false);
    }
    private static String workflowName(WorkflowKey workflow, AppConfig config) {
        String key = workflow.value();
        if (workflow.rawWorkflowName()) {
            WorkflowPricing.Rule rule = config.workflowPriceRules.get(key);
            return rule == null ? key : rule.name();
        }
        if (key.isBlank()) return "未提供类型";
        return config.workflowNames != null ? config.workflowNames.getOrDefault(key, key) : key;
    }
    private static String clean(String name) { return name.replaceAll("[\\r\\n\\t｜]", " "); }
    private static BigDecimal percent(BigDecimal part, BigDecimal total) {
        return total.signum() == 0 ? BigDecimal.ZERO.setScale(1) : part.multiply(BigDecimal.valueOf(100)).divide(total, 1, RoundingMode.HALF_UP);
    }
    private static String number(long n) { return String.format(Locale.US, "%,d", n); }
    private static WorkflowPricing.Estimate sumEstimates(List<Ranking> rows) {
        return rows.stream().map(Ranking::amountEstimate)
                .reduce(WorkflowPricing.Estimate.unavailable(0), WorkflowPricing.Estimate::plus);
    }
    private static String formatEstimate(WorkflowPricing.Estimate estimate) {
        String amount;
        if (estimate.low() == null) amount = "未估算";
        else if (estimate.low().compareTo(estimate.high()) == 0) amount = number(estimate.low());
        else amount = number(estimate.low()) + "–" + number(estimate.high());
        return estimate.pricedCount() == estimate.totalCount() ? amount
                : amount + "（覆盖 " + number(estimate.pricedCount()) + "/" + number(estimate.totalCount()) + " 单）";
    }
    private static String amount(BigDecimal fee, long missingFeeCount, boolean enabled, WorkflowPricing.Estimate estimate) {
        if (estimate != null) return formatEstimate(estimate);
        return !enabled || missingFeeCount > 0 ? "未统计" : number(fee);
    }
    // Keep decimal fee precision. No currency or fee multiplier is invented.
    private static String number(BigDecimal n) {
        DecimalFormat format = new DecimalFormat("#,##0.############################", DecimalFormatSymbols.getInstance(Locale.US));
        return format.format(n.stripTrailingZeros());
    }
}
