package com.zaremate.tsa_anticheat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import com.zaremate.tsa_anticheat.PacketIntegrityManager.PendingCheck;
import com.zaremate.tsa_anticheat.PacketIntegrityManager.Result;

/** Packet validation and notification decisions, independent of Minecraft delivery. */
final class PacketIntegrityChecks {
    private static final String DOMAIN = "tsa-anticheat:packet-integrity:v1";
    private static final HexFormat HEX = HexFormat.of();

    private PacketIntegrityChecks() {}

    public static String createResponse(UUID playerUuid, String challenge) {
        return sha256(DOMAIN + "|" + playerUuid + "|" + challenge);
    }

    static Result evaluateResponse(UUID playerUuid, PendingCheck pending, String challenge, String response,
                                   long receivedAt, long timeoutMillis,
                                   java.util.function.Consumer<String> timedOut,
                                   java.util.function.BiConsumer<Result, String> completed) {
        if (pending == null) return Result.NO_CHECK;
        if (receivedAt - pending.createdAt() > timeoutMillis) {
            timedOut.accept("response arrived after " + timeoutMillis + " ms");
            return Result.TIMEOUT;
        }
        if (!constantTimeEquals(pending.challenge(), challenge)) {
            completed.accept(Result.MODIFIED, "challenge was modified");
            return Result.MODIFIED;
        }
        if (!constantTimeEquals(createResponse(playerUuid, pending.challenge()), response)) {
            completed.accept(Result.MODIFIED, "response hash was modified");
            return Result.MODIFIED;
        }
        completed.accept(Result.PASS, "challenge and response matched");
        return Result.PASS;
    }

    static void onTimeout(PendingCheck pending, String reason,
                          java.util.function.Consumer<PendingCheck> retry,
                          java.util.function.BiConsumer<Result, String> completed) {
        if (pending.canRetry()) {
            retry.accept(pending);
        } else {
            completed.accept(Result.TIMEOUT, reason + " after 3 attempts");
        }
    }

    static void publishNotifications(Result result, UUID requester, boolean bypass,
                                     java.util.function.Consumer<Boolean> chat, Runnable discord) {
        if (result == Result.MODIFIED || result == Result.TIMEOUT) {
            chat.accept(requester != null || !bypass);
            discord.run();
        }
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            return HEX.formatHex(
                    digest.digest(value.getBytes(StandardCharsets.UTF_8))
            );
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static boolean constantTimeEquals(String first, String second) {
        return MessageDigest.isEqual(
                first.getBytes(StandardCharsets.UTF_8),
                second.getBytes(StandardCharsets.UTF_8)
        );
    }

}
