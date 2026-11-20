package com.zaremate.tsa_anticheat;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PacketIntegrityRetryTest {
    @Test void retriesStopAfterThirdAttemptAndPreserveChallengeAndRequester() {
        UUID requester = UUID.randomUUID();
        var first = new PacketIntegrityManager.PendingCheck("challenge", 100, null, requester, 1);
        assertTrue(first.canRetry());
        var second = first.nextAttempt(200);
        assertEquals(2, second.attempt());
        assertEquals(200, second.createdAt());
        assertTrue(second.canRetry());
        var third = second.nextAttempt(300);
        assertEquals(3, third.attempt());
        assertEquals(300, third.createdAt());
        assertFalse(third.canRetry());
        assertEquals(first.challenge(), third.challenge());
        assertEquals(requester, third.requester());
        assertEquals(100, first.createdAt());
    }

    @Test void unansweredAttemptsPublishExactlyOneFinalTimeout() {
        var pending = check(1, 0);
        var retries = new java.util.ArrayList<PacketIntegrityManager.PendingCheck>();
        var results = new java.util.ArrayList<PacketIntegrityManager.Result>();
        var reasons = new java.util.ArrayList<String>();
        for (int attempt = 1; attempt <= 3; attempt++) {
            PacketIntegrityChecks.onTimeout(pending, "no response", retries::add,
                    (result, reason) -> { results.add(result); reasons.add(reason); });
            if (attempt < 3) {
                assertTrue(results.isEmpty(), "Intermediate timeouts must stay silent");
                assertEquals(attempt, retries.size());
                pending = retries.getLast().nextAttempt(attempt * 5001L);
            }
        }
        assertEquals(2, retries.size());
        assertEquals(java.util.List.of(PacketIntegrityManager.Result.TIMEOUT), results);
        assertEquals(java.util.List.of("no response after 3 attempts"), reasons);
    }

    @Test void lateResponsesUseTheSameThreeAttemptLimit() {
        var pending = check(1, 0);
        var retries = new java.util.ArrayList<PacketIntegrityManager.PendingCheck>();
        var results = new java.util.ArrayList<PacketIntegrityManager.Result>();
        for (int attempt = 1; attempt <= 3; attempt++) {
            var current = pending;
            PacketIntegrityChecks.evaluateResponse(PLAYER, current, "challenge", "ignored", current.createdAt() + 5001,
                    5000, reason -> PacketIntegrityChecks.onTimeout(current, reason, retries::add,
                            (result, detail) -> results.add(result)),
                    (result, reason) -> fail("Late responses must go through timeout handling"));
            if (attempt < 3) {
                assertTrue(results.isEmpty());
                pending = retries.getLast().nextAttempt(attempt * 6000L);
            }
        }
        assertEquals(2, retries.size());
        assertEquals(java.util.List.of(PacketIntegrityManager.Result.TIMEOUT), results);
    }

    @Test void validResponseOnAnyAttemptIncludingTimeoutBoundaryPasses() {
        for (int attempt = 1; attempt <= 3; attempt++) {
            var results = new java.util.ArrayList<PacketIntegrityManager.Result>();
            var result = PacketIntegrityChecks.evaluateResponse(PLAYER, check(attempt, 10000), "challenge",
                    PacketIntegrityChecks.createResponse(PLAYER, "challenge"), 15000, 5000,
                    reason -> fail("Receipt at the deadline must be accepted"),
                    (status, reason) -> results.add(status));
            assertEquals(PacketIntegrityManager.Result.PASS, result);
            assertEquals(java.util.List.of(PacketIntegrityManager.Result.PASS), results);
        }
    }

    @Test void modifiedChallengeOrHashFailsImmediatelyWithoutRetry() {
        for (int attempt = 1; attempt <= 3; attempt++) {
            for (boolean modifiedChallenge : new boolean[]{true, false}) {
                var results = new java.util.ArrayList<PacketIntegrityManager.Result>();
                PacketIntegrityChecks.evaluateResponse(PLAYER, check(attempt, 10000),
                        modifiedChallenge ? "tampered" : "challenge", "tampered", 10001, 5000,
                        reason -> fail("Modified responses must not retry"),
                        (status, reason) -> results.add(status));
                assertEquals(java.util.List.of(PacketIntegrityManager.Result.MODIFIED), results);
            }
        }
    }

    @Test void unsolicitedResponseDoesNotFinishOrRetry() {
        assertEquals(PacketIntegrityManager.Result.NO_CHECK,
                PacketIntegrityChecks.evaluateResponse(PLAYER, null, "challenge", "hash", 0, 5000,
                        reason -> fail("No check to retry"), (result, reason) -> fail("No result to publish")));
    }

    @Test void passNeverSendsChatOrDiscordEvenForManualChecks() {
        for (UUID requester : new UUID[]{null, UUID.randomUUID()}) {
            for (boolean bypass : new boolean[]{true, false}) {
                PacketIntegrityChecks.publishNotifications(PacketIntegrityManager.Result.PASS, requester, bypass,
                        broadcast -> fail("PASS must not send chat"), () -> fail("PASS must not send Discord"));
            }
        }
    }

    @Test void failuresNotifyDiscordAndRespectStaffBroadcastPolicy() {
        for (var result : new PacketIntegrityManager.Result[]{PacketIntegrityManager.Result.TIMEOUT,
                PacketIntegrityManager.Result.MODIFIED}) {
            for (UUID requester : new UUID[]{null, UUID.randomUUID()}) {
                for (boolean bypass : new boolean[]{true, false}) {
                    var chat = new java.util.ArrayList<Boolean>();
                    var discord = new java.util.concurrent.atomic.AtomicInteger();
                    PacketIntegrityChecks.publishNotifications(result, requester, bypass, chat::add,
                            discord::incrementAndGet);
                    assertEquals(java.util.List.of(requester != null || !bypass), chat);
                    assertEquals(1, discord.get());
                }
            }
        }
    }

    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static PacketIntegrityManager.PendingCheck check(int attempt, long sentAt) {
        return new PacketIntegrityManager.PendingCheck("challenge", sentAt, null, null, attempt);
    }
}
