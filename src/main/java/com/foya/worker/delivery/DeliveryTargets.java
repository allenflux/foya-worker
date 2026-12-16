package com.foya.worker.delivery;

import com.foya.worker.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Daily and hourly sends must deduplicate recipients using the original stable key. */
public record DeliveryTargets(TelegramDirectory directory) {
    public record DeliveryTarget(TelegramBotConfig bot, AppConfig config) {}

    public List<DeliveryTarget> targets(AppConfig config) {
        Map<String,DeliveryTarget> targets = new LinkedHashMap<>();
        for (TelegramBotConfig bot : config.telegramBots) {
            if (!bot.enabled || bot.token.isBlank()) continue;
            Set<String> chats = new LinkedHashSet<>();
            if (!bot.chatId.isBlank()) chats.add(bot.chatId);
            if (bot.autoDiscover) directory.chatsFor(bot).forEach(chat -> chats.add(chat.chatId()));
            for (String chat : chats) {
                AppConfig target = Json.MAPPER.convertValue(config, AppConfig.class);
                target.telegramBotToken = bot.token; target.telegramChatId = chat; target.telegramThreadId = bot.threadId;
                targets.putIfAbsent(recipientKey(target, config.timezone), new DeliveryTarget(bot, target));
            }
        }
        return List.copyOf(targets.values());
    }
    public static String recipientKey(AppConfig config, String timezone) {
        return digest(timezone + "\n" + config.telegramChatId + "\n" + config.telegramThreadId + "\n" + config.telegramBotToken);
    }
    public static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
