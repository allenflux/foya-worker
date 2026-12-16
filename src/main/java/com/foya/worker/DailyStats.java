package com.foya.worker;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
