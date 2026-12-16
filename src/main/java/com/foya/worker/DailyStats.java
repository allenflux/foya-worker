package com.foya.worker;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** A complete day of aggregates only. Raw task records and credentials are never cached. */
public class DailyStats {
    static final int LEGACY_SCHEMA = 1;
    static final int BILLING_SCHEMA = 2;
    public int schemaVersion = LEGACY_SCHEMA;
    public String date;
    public String timezone;
    public String fetchedAt;
    public String sourceFingerprint;
    public long totalCount;
    public BigDecimal totalFee = BigDecimal.ZERO;
    public long missingFeeCount;
    public List<String> feeWarnings = new ArrayList<>();
    public int requestCount;
    public List<Bucket> buckets = new ArrayList<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, WorkflowObservation> latestWorkflows = new TreeMap<>();

    /** Only the legacy local format has no fingerprint in the filename. Its caller filters by source after decoding. */
    static DailyStats decode(byte[] bytes, LocalDate date) throws IOException {
        try {
            DailyStats day = Json.MAPPER.readerFor(DailyStats.class)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                            DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                    .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .readValue(bytes);
            if (day == null || !date.toString().equals(day.date)) throw new IllegalArgumentException();
            day.validate();
            return day;
        } catch (IOException | RuntimeException e) {
            throw new IOException("每日缓存内容格式、日期、数据源或汇总校验失败");
        }
    }

    static DailyStats decode(byte[] bytes, LocalDate date, String fingerprint) throws IOException {
        DailyStats day = decode(bytes, date);
        if (!fingerprint.equals(day.sourceFingerprint)) throw new IOException("每日缓存数据源校验失败");
        return day;
    }

    void validate() throws IOException {
        try {
            if ((schemaVersion != LEGACY_SCHEMA && schemaVersion != BILLING_SCHEMA)
                    || sourceFingerprint == null || !sourceFingerprint.matches("[a-f0-9]{64}")
                    || requestCount < 0 || feeWarnings == null) throw new IllegalArgumentException();
            LocalDate day = LocalDate.parse(date);
            ZoneId zone = ZoneId.of(timezone);
            Instant.parse(fetchedAt);
            long count = 0, missing = 0;
            BigDecimal fee = BigDecimal.ZERO;
            Set<BucketKey> keys = new HashSet<>();
            for (Bucket bucket : buckets) {
                if (!bucket.validFor(schemaVersion) || !keys.add(bucket.key())) throw new IllegalArgumentException();
                count = Math.addExact(count, bucket.count());
                missing = Math.addExact(missing, bucket.missingFeeCount());
                fee = fee.add(bucket.fee());
            }
            if (count != totalCount || missing != missingFeeCount || fee.compareTo(totalFee) != 0)
                throw new IllegalArgumentException();
            // Non-successful observations legitimately have no corresponding billing bucket.
            for (var entry : latestWorkflows.entrySet()) {
                WorkflowObservation sample = entry.getValue();
                if (entry.getKey().isBlank() || sample.workflowName().isBlank()
                        || !Instant.parse(sample.createdAt()).atZone(zone).toLocalDate().equals(day))
                    throw new IllegalArgumentException();
            }
        } catch (RuntimeException e) {
            throw new IOException("每日缓存内容格式、日期、数据源或汇总校验失败");
        }
    }

    /** Latest named task per type, with its creation time in ISO UTC. Older summaries omit this field. */
    public record WorkflowObservation(String workflowName, String createdAt) {}

    public record Bucket(String hashKey, String taskType, long count, BigDecimal fee, long missingFeeCount,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Billing billing) {
        public Bucket(String hashKey, String taskType, long count, BigDecimal fee, long missingFeeCount) {
            this(hashKey, taskType, count, fee, missingFeeCount, null);
        }
        public Bucket(String hashKey, String taskType, long count, BigDecimal fee) {
            this(hashKey, taskType, count, fee, 0);
        }
        BucketKey key() { return BucketKey.from(hashKey, taskType, billing); }
        boolean validFor(int schema) {
            return hashKey != null && taskType != null && count > 0 && fee != null
                    && missingFeeCount >= 0 && missingFeeCount <= count
                    && (schema == LEGACY_SCHEMA ? billing == null : billing != null && billing.validFor(count));
        }
    }

    record BucketKey(String hashKey, String taskType, String workflowName, String imageTier, String videoTier) {
        static BucketKey from(String hashKey, String taskType, Billing billing) {
            return billing == null ? new BucketKey(hashKey, taskType, "", "", "")
                    : new BucketKey(hashKey, taskType, billing.workflowName, billing.imageTier, billing.videoTier);
        }
    }

    /** Exact usage sums and matching task counts. A zero known-count means the source omitted that usage. */
    public record Billing(String workflowName, String imageTier, String videoTier,
                          BigDecimal imageUnits, long imageKnownCount,
                          BigDecimal outputSeconds, long outputKnownCount,
                          BigDecimal inputAudioSeconds, long inputAudioKnownCount) {
        private boolean validFor(long count) {
            return workflowName != null && imageTier != null && videoTier != null
                    && validUsage(imageUnits, imageKnownCount, count)
                    && validUsage(outputSeconds, outputKnownCount, count)
                    && validUsage(inputAudioSeconds, inputAudioKnownCount, count);
        }

        private static boolean validUsage(BigDecimal value, long known, long count) {
            return known >= 0 && known <= count && value != null && value.signum() >= 0
                    && (known > 0 || value.signum() == 0);
        }
    }
}
