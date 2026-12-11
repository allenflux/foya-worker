package com.foya.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Reads only explicit or structurally known usage fields. Media URLs are never opened or retained. */
final class P0BillingUsage {
    private static final JsonNode MISSING = MissingNode.getInstance();
    private static final Set<String> IMAGE_TIERS = Set.of("S", "M", "L", "XL", "XXL");
    private static final Set<String> VIDEO_TIERS = Set.of("480p", "720p", "1080p", "1440p", "2160p");
    private static final Pattern DIMENSIONS = Pattern.compile("^(\\d{1,9})\\s*[x×*]\\s*(\\d{1,9})$", Pattern.CASE_INSENSITIVE);
    private static final Pattern MEDIA_URL = Pattern.compile("(?i)^(?:https?://|s3://|oss://|enc:|data:image/)[^\\s]+$");
    private static final Pattern NON_IMAGE_URL = Pattern.compile("(?i)\\.(?:mp4|mov|webm|avi|mkv|mp3|wav|ogg|aac|flac|m4a)(?:[?#]|$)");

    private P0BillingUsage() {}

    static DailyStats.Billing read(JsonNode row) {
        String workflow = text(row, "workflow_name", "workflowName");
        if (workflow.isEmpty()) workflow = text(row.path("workflow"), "name", "workflow_name", "workflowName");
        JsonNode output = structuredOutput(row);
        JsonNode images = outputs(output, "images", "image_urls", "imageUrls", "outputs", "files");
        JsonNode media = outputs(output, "videos", "audios", "media", "outputs", "files");

        BigDecimal imagesGenerated = number(row, "output_image_count", "outputImageCount", "image_count", "imageCount",
                "num_images", "numImages");
        if (imagesGenerated == null) imagesGenerated = number(output, "image_count", "imageCount", "output_image_count", "outputImageCount");
        if (imagesGenerated == null || imagesGenerated.stripTrailingZeros().scale() > 0)
            imagesGenerated = imageCount(images);

        BigDecimal outputSeconds = seconds(row,
                new String[]{"output_duration_seconds", "outputDurationSeconds", "output_seconds", "outputSeconds",
                        "output_video_duration", "outputVideoDuration", "output_audio_duration", "outputAudioDuration",
                        "output_duration", "outputDuration"},
                new String[]{"output_duration_ms", "outputDurationMs"});
        if (outputSeconds == null) {
            outputSeconds = media.isMissingNode() ? outputMediaSeconds(output) : sumDurations(media);
        }

        BigDecimal inputSeconds = seconds(row,
                new String[]{"input_audio_duration_seconds", "inputAudioDurationSeconds", "input_audio_seconds", "inputAudioSeconds",
                        "input_audio_duration", "inputAudioDuration"},
                new String[]{"input_audio_duration_ms", "inputAudioDurationMs"});
        if (inputSeconds == null) {
            JsonNode audio = child(row, "input_audio", "inputAudio");
            if (audio.isMissingNode()) audio = child(row.path("input"), "audio", "input_audio", "inputAudio");
            inputSeconds = sumDurations(audio);
        }

        String imageTier = imageTier(row);
        if (imageTier.isEmpty()) imageTier = sharedTier(images.isMissingNode() ? output : images, P0BillingUsage::imageTier);
        String videoTier = videoTier(row);
        if (videoTier.isEmpty()) videoTier = sharedTier(media.isMissingNode() ? output : media, P0BillingUsage::videoTier);
        return new DailyStats.Billing(workflow, imageTier, videoTier,
                zeroIfUnknown(imagesGenerated), known(imagesGenerated),
                zeroIfUnknown(outputSeconds), known(outputSeconds),
                zeroIfUnknown(inputSeconds), known(inputSeconds));
    }

    private static JsonNode structuredOutput(JsonNode row) {
        JsonNode value = child(row, "out_data", "outData", "output", "outputs");
        // Some sources encode the same output structure as a JSON string.
        if (value.isTextual() && value.textValue().length() <= 64 * 1024) {
            String raw = value.textValue().stripLeading();
            if (raw.startsWith("{") || raw.startsWith("[")) {
                try { return Json.MAPPER.readTree(raw); }
                catch (com.fasterxml.jackson.core.JsonProcessingException ignored) { return MISSING; }
            }
        }
        return value;
    }

    private static JsonNode outputs(JsonNode value, String... names) {
        return value.isArray() ? value : child(value, names);
    }

    private static BigDecimal imageCount(JsonNode images) {
        if (!images.isArray() || images.isEmpty()) return null;
        for (JsonNode image : images) {
            if (image.isTextual()) {
                if (!isImageUrl(image.textValue())) return null;
            } else if (image.isObject()) {
                String kind = text(image, "type", "mime_type", "mimeType", "content_type", "contentType")
                        .toLowerCase(Locale.ROOT);
                if (!(kind.startsWith("image/") || kind.equals("image")
                        || (kind.isEmpty() && isImageUrl(text(image, "image_url", "imageUrl", "url"))))) return null;
            } else return null;
        }
        return BigDecimal.valueOf(images.size());
    }

    private static boolean isImageUrl(String value) {
        return MEDIA_URL.matcher(value).matches() && !NON_IMAGE_URL.matcher(value).find();
    }

    private static BigDecimal sumDurations(JsonNode values) {
        if (!values.isArray()) return mediaSeconds(values);
        if (values.isEmpty()) return null;
        BigDecimal sum = BigDecimal.ZERO;
        for (JsonNode value : values) {
            BigDecimal duration = mediaSeconds(value);
            if (duration == null) return null; // A partial list of durations is not the task's output length.
            sum = sum.add(duration);
        }
        return sum;
    }

    private static BigDecimal mediaSeconds(JsonNode value) {
        if (!value.isObject()) return null;
        BigDecimal seconds = mediaDurationFields(value);
        if (seconds == null) seconds = mediaDurationFields(child(value, "video", "audio", "metadata", "media_metadata", "mediaMetadata"));
        return seconds;
    }

    private static BigDecimal outputMediaSeconds(JsonNode output) {
        // A top-level elapsed duration isn't enough unless the output identifies a media asset.
        if (!text(output, "video_url", "videoUrl", "audio_url", "audioUrl", "url").isEmpty())
            return mediaSeconds(output);
        return mediaDurationFields(child(output, "video", "audio", "metadata", "media_metadata", "mediaMetadata"));
    }

    private static BigDecimal mediaDurationFields(JsonNode value) {
        return seconds(value, new String[]{"duration_seconds", "durationSeconds", "seconds",
                "duration", "video_duration", "videoDuration", "audio_duration", "audioDuration"},
                new String[]{"duration_ms", "durationMs"});
    }

    private static BigDecimal seconds(JsonNode value, String[] secondFields, String[] millisecondFields) {
        BigDecimal seconds = number(value, secondFields);
        if (seconds != null) return seconds;
        BigDecimal millis = number(value, millisecondFields);
        return millis == null ? null : millis.movePointLeft(3);
    }

    private static String imageTier(JsonNode row) {
        String explicit = explicitTier(row, IMAGE_TIERS, true, "image_tier", "imageTier", "image_size", "imageSize",
                "image_resolution", "imageResolution", "size", "resolution");
        if (!explicit.isEmpty()) return explicit;
        long area = pixelArea(row, "image_width", "imageWidth", "image_height", "imageHeight",
                "image_dimensions", "imageDimensions", "image_size", "imageSize", "image_resolution", "imageResolution");
        if (area <= 0) return "";
        if (area <= 1_000_000) return "S";
        if (area <= 2_000_000) return "M";
        if (area <= 4_000_000) return "L";
        if (area <= 8_000_000) return "XL";
        return "XXL";
    }

    private static String videoTier(JsonNode row) {
        String explicit = explicitTier(row, VIDEO_TIERS, false,
                "video_tier", "videoTier", "video_resolution", "videoResolution", "resolution");
        if (!explicit.isEmpty()) return explicit;
        long area = pixelArea(row, "video_width", "videoWidth", "video_height", "videoHeight",
                "video_dimensions", "videoDimensions", "video_resolution", "videoResolution");
        if (area <= 0) return "";
        if (area <= 600_000) return "480p";
        if (area <= 1_400_000) return "720p";
        if (area <= 2_800_000) return "1080p";
        if (area <= 5_500_000) return "1440p";
        return "2160p";
    }

    private static String explicitTier(JsonNode row, Set<String> tiers, boolean uppercase, String... fields) {
        for (String field : fields) {
            String raw = text(row, field);
            String tier = uppercase ? raw.toUpperCase(Locale.ROOT) : raw.toLowerCase(Locale.ROOT);
            if (tiers.contains(tier)) return tier;
        }
        return "";
    }

    private static String sharedTier(JsonNode outputs, Function<JsonNode, String> tier) {
        if (!outputs.isArray()) return tier.apply(outputs);
        String same = "";
        for (JsonNode item : outputs) {
            String current = tier.apply(item);
            if (current.isEmpty() || !same.isEmpty() && !same.equals(current)) return "";
            same = current;
        }
        return same;
    }

    private static long pixelArea(JsonNode row, String widthField, String widthAlias, String heightField, String heightAlias,
                                  String... dimensionFields) {
        long width = dimension(text(row, widthField, widthAlias, "width"));
        long height = dimension(text(row, heightField, heightAlias, "height"));
        if (width > 0 && height > 0) return width * height;
        for (String field : dimensionFields) {
            long area = pixelArea(row.path(field));
            if (area > 0) return area;
        }
        return pixelArea(child(row, "dimensions", "size", "resolution"));
    }

    private static long pixelArea(JsonNode value) {
        if (value.isObject()) return dimension(text(value, "width")) * dimension(text(value, "height"));
        if (!value.isTextual()) return 0;
        var matcher = DIMENSIONS.matcher(value.textValue().trim());
        return matcher.matches() ? dimension(matcher.group(1)) * dimension(matcher.group(2)) : 0;
    }

    private static long dimension(String value) {
        if (value.isEmpty() || value.length() > 9 || !value.chars().allMatch(c -> c >= '0' && c <= '9')) return 0;
        return Long.parseLong(value);
    }

    private static BigDecimal number(JsonNode row, String... names) {
        for (String name : names) {
            JsonNode value = row.path(name);
            if (!value.isNumber() && !value.isTextual()) continue;
            String raw = value.asText().trim();
            if (raw.length() > 64) continue;
            try {
                BigDecimal parsed = new BigDecimal(raw);
                int scale = parsed.scale();
                if (parsed.signum() >= 0 && scale >= -18 && scale <= 12 && parsed.precision() - scale <= 18) return parsed;
            } catch (NumberFormatException ignored) {
                // Missing or nonnumeric usage must remain unknown.
            }
        }
        return null;
    }

    private static JsonNode child(JsonNode value, String... names) {
        for (String name : names) if (value.hasNonNull(name)) return value.path(name);
        return MISSING;
    }

    private static String text(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode value = node.path(name);
            if (value.isNumber() || value.isTextual() && !value.textValue().isBlank()) return value.asText().trim();
        }
        return "";
    }

    private static long known(BigDecimal value) { return value == null ? 0 : 1; }
    private static BigDecimal zeroIfUnknown(BigDecimal value) { return value == null ? BigDecimal.ZERO : value; }
}
