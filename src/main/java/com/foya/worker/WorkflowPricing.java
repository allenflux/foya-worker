package com.foya.worker;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;

/** Current CNY unit prices keyed by the exact upstream Workflow name. */
public final class WorkflowPricing {
    public static final String AMOUNT_SOURCE = "workflow_price_rule";
    public static final String CURRENCY = "CNY";
    private static final String SINGLE = "single";
    private static final Set<String> IMAGE_TIERS = Set.of("S", "M", "L", "XL", "XXL");
    private static final Set<String> VIDEO_TIERS = Set.of("480p", "720p", "1080p", "1440p", "2160p");

    public record Rule(String name, String unit, Map<String, BigDecimal> prices) {}

    public record Estimate(BigDecimal low, BigDecimal high, long pricedCount, long totalCount) {
        static Estimate unavailable(long totalCount) { return new Estimate(null, null, 0, totalCount); }

        Estimate plus(Estimate other) {
            return new Estimate(add(low, other.low), add(high, other.high),
                    Math.addExact(pricedCount, other.pricedCount), Math.addExact(totalCount, other.totalCount));
        }

        /** Legacy amount fields require both complete coverage and a single amount. */
        public BigDecimal exactFee() {
            return pricedCount == totalCount && low != null && low.compareTo(high) == 0 ? low : null;
        }

        private static BigDecimal add(BigDecimal a, BigDecimal b) {
            if (a == null) return b;
            return b == null ? a : a.add(b);
        }
    }

    private record Usage(BigDecimal quantity, long knownCount) {}

    private WorkflowPricing() {}

    public static void validateRules(Map<String, Rule> rules) {
        if (rules == null || rules.size() > 10000)
            throw new IllegalArgumentException("Workflow name 价格表应为 JSON 对象，最多 10000 项。");
        for (var entry : rules.entrySet()) {
            Rule rule = entry.getValue();
            if (!validText(entry.getKey()) || !entry.getKey().equals(entry.getKey().strip())
                    || rule == null || !validText(rule.name()) || rule.unit() == null
                    || rule.prices() == null || rule.prices().isEmpty())
                throw new IllegalArgumentException("Workflow name 价格规则需要有效的名称、计费单位和至少一项价格。");

            AppConfig.validatePrices(rule.prices());
            Set<String> tiers = rule.prices().keySet();
            boolean flat = tiers.equals(Set.of(SINGLE));
            boolean validTiers = switch (rule.unit()) {
                case "per_task", "per_input_audio_second" -> flat;
                case "per_image" -> IMAGE_TIERS.containsAll(tiers);
                case "per_output_second" -> flat || VIDEO_TIERS.containsAll(tiers);
                default -> false;
            };
            if (!validTiers) throw new IllegalArgumentException("计费单位和价格档位不匹配。");
        }
    }

    private static boolean validText(String value) {
        return value != null && !value.isBlank() && value.length() <= 256
                && value.codePoints().noneMatch(Character::isISOControl);
    }

    static Estimate estimate(DailyStats.Bucket bucket, Map<String, Rule> rules) {
        DailyStats.Billing billing = bucket.billing();
        if (billing == null || billing.workflowName() == null || billing.workflowName().isBlank())
            return Estimate.unavailable(bucket.count());
        Rule rule = rules.get(billing.workflowName());
        if (rule == null) return Estimate.unavailable(bucket.count());

        Usage usage = switch (rule.unit()) {
            case "per_task" -> new Usage(BigDecimal.valueOf(bucket.count()), bucket.count());
            case "per_image" -> new Usage(billing.imageUnits(), billing.imageKnownCount());
            case "per_output_second" -> new Usage(billing.outputSeconds(), billing.outputKnownCount());
            case "per_input_audio_second" -> new Usage(billing.inputAudioSeconds(), billing.inputAudioKnownCount());
            default -> throw new IllegalArgumentException("不支持的工作流计费单位。");
        };
        if (usage.knownCount() == 0) return Estimate.unavailable(bucket.count());

        Map<String, BigDecimal> prices = rule.prices();
        BigDecimal rate = prices.get(SINGLE);
        if (rate != null) return estimate(bucket, usage, rate, rate);
        String tier = rule.unit().equals("per_image") ? billing.imageTier() : billing.videoTier();
        if (tier != null && !tier.isBlank()) {
            rate = prices.get(tier);
            return rate == null ? Estimate.unavailable(bucket.count()) : estimate(bucket, usage, rate, rate);
        }
        BigDecimal min = prices.values().stream().min(BigDecimal::compareTo).orElseThrow();
        BigDecimal max = prices.values().stream().max(BigDecimal::compareTo).orElseThrow();
        return estimate(bucket, usage, min, max);
    }

    private static Estimate estimate(DailyStats.Bucket bucket, Usage usage, BigDecimal min, BigDecimal max) {
        return new Estimate(usage.quantity().multiply(min), usage.quantity().multiply(max),
                usage.knownCount(), bucket.count());
    }
}
