package com.zaremate.tsa_anticheat;

import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import net.neoforged.fml.loading.FMLPaths;

public final class PacketIntegrityManager {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private static final Map<UUID, PendingCheck> PENDING = new ConcurrentHashMap<>();

    private PacketIntegrityManager() {
    }

    public static void start(ServerPlayer player, UUID requester) {
        if (!player.server.isDedicatedServer()) return;
        PlayerSnapshot snapshot = PlayerSnapshot.capture(player);
        TsaWorker.execute(() -> {
            String challenge = randomChallenge();
            snapshot.onServer(() -> {
                PENDING.put(snapshot.uuid(), new PendingCheck(challenge,
                        System.currentTimeMillis(), snapshot, requester, 1));
                PacketDistributor.sendToPlayer(player, new PacketIntegrityChallengePayload(challenge));
            });
        });
    }

    public static void handleResponse(ServerPlayer player, PacketIntegrityResponsePayload response) {
        if (!player.server.isDedicatedServer()) return;
        PendingCheck pending = PENDING.remove(player.getUUID());
        if (pending == null) return;
        long receivedAt = System.currentTimeMillis();
        PlayerSnapshot snapshot = PlayerSnapshot.capture(player);
        TsaWorker.execute(() -> processResponse(snapshot, pending, response, receivedAt));
    }

    private static Result processResponse(PlayerSnapshot player, PendingCheck pending,
                                         PacketIntegrityResponsePayload response, long receivedAt) {
        return PacketIntegrityChecks.evaluateResponse(player.uuid(), pending, response.challenge(), response.response(), receivedAt,
                TsaAnticheatConfig.packetCheckTimeoutMillis(),
                reason -> retryOrTimeout(pending, reason),
                (result, reason) -> finish(player, pending, result, reason));
    }

    private static final java.util.concurrent.atomic.AtomicBoolean EXPIRING =
            new java.util.concurrent.atomic.AtomicBoolean();

    public static void expireChecks() {
        if (!EXPIRING.compareAndSet(false, true)) return;
        long now = System.currentTimeMillis();
        TsaWorker.submit(() -> {
            PENDING.forEach((uuid, pending) -> {
                if (now - pending.createdAt() > TsaAnticheatConfig.packetCheckTimeoutMillis()
                        && PENDING.remove(uuid, pending)) {
                    String reason = "no response received within " + TsaAnticheatConfig.packetCheckTimeoutText();
                    retryOrTimeout(pending, reason);
                }
            });
            return null;
        }).whenComplete((ignored, error) -> {
            EXPIRING.set(false);
            if (error != null) TsaAnticheat.LOGGER.error("Failed to expire packet checks", error);
        });
    }

    private static void retryOrTimeout(PendingCheck pending, String reason) {
        PacketIntegrityChecks.onTimeout(pending, reason, check -> {
            // Reuse the challenge so a delayed response to an earlier send remains valid.
            // Start the next timeout only when the server actually sends the retry.
            pending.player().onServer(() -> {
                PendingCheck retry = pending.nextAttempt(System.currentTimeMillis());
                if (PENDING.putIfAbsent(pending.player().uuid(), retry) == null) {
                    PacketDistributor.sendToPlayer(pending.player().connection(),
                            new PacketIntegrityChallengePayload(retry.challenge()));
                }
            });
        }, (result, detail) -> finish(pending.player(), pending, result, detail));
    }

    static void clear() {
        PENDING.clear();
        EXPIRING.set(false);
    }

    public static String createResponse(UUID playerUuid, String challenge) {
        return PacketIntegrityChecks.createResponse(playerUuid, challenge);
    }

    private static void finish(
            PlayerSnapshot player,
            PendingCheck pending,
            Result result,
            String reason
    ) {
        writeResult(player.name(), player.uuid(), result, reason);

        String message = "Packet integrity check for " +
                player.name() +
                ": " + result;

        if (result == Result.MODIFIED) {
            message += " (" + reason + ")";
        }

        publishResult(player, result, reason, pending.requester());
        System.out.println("[TSA Anticheat] " + message);
    }

    private static void publishResult(PlayerSnapshot player, Result result, String reason, UUID requester) {
        String playerName = player.name();
        UUID playerUuid = player.uuid();
        // Automatic login packet checks stay quiet for bypassed staff.
        // Successful checks remain in history and console only.
        PacketIntegrityChecks.publishNotifications(result, requester, player.bypass(),
                broadcast -> player.publish(requester, "[TSA] " + messageFor(playerName, result, reason),
                        "[TSA Anticheat] " + messageFor(playerName, result, reason), broadcast),
                () -> DiscordWebhook.send(playerName, playerUuid.toString(), result.name(), reason));
    }

    private static String messageFor(String playerName, Result result, String reason) {
        return "Packet integrity check for " + playerName + ": " + result
                + (result == Result.MODIFIED ? " (" + reason + ")" : "");
    }

    private static void writeResult(
            String playerName,
            UUID playerUuid,
            Result result,
            String reason
    ) {
        Path directory = FMLPaths.CONFIGDIR.get().resolve(TsaAnticheat.MOD_ID);
        Path file = directory.resolve(playerUuid + ".txt");

        String timestamp = DateTimeFormatter.ISO_INSTANT.format(Instant.now());
        String line = timestamp + " | PACKET_CHECK | " + result +
                " | " + reason;

        try {
            Files.createDirectories(directory);
            Files.writeString(
                    file,
                    line + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        } catch (Exception exception) {
            System.err.println(
                    "Failed to write packet integrity result for " + playerName
            );
            exception.printStackTrace();
        }
    }

    private static String randomChallenge() {
        byte[] challenge = new byte[32];
        RANDOM.nextBytes(challenge);
        return HEX.formatHex(challenge);
    }

    public record PendingCheck(
            String challenge,
            long createdAt,
            PlayerSnapshot player,
            UUID requester,
            int attempt
    ) {
        boolean canRetry() {
            return attempt < 3;
        }

        PendingCheck nextAttempt(long sentAt) {
            return new PendingCheck(challenge, sentAt, player, requester, attempt + 1);
        }
    }

    public enum Result {
        PASS,
        MODIFIED,
        TIMEOUT,
        NO_CHECK
    }
}
