package io.uqp.workspace.domain.engineering;

import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.domain.engineering.RepairEvidence.Proof;
import io.uqp.workspace.domain.engineering.RepairEvidence.Scope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RepairEvidenceTest
{
    private static final String INPUT = "a".repeat(64);
    private static final String OUTPUT = "b".repeat(64);
    private static final String VERSION = "c".repeat(64);
    private static final String DAY = "2024-02-29";
    private static final Scope SCOPE = new Scope("quality", "daily", "run-1", "approval-1", VERSION, "etl.service", DAY);
    private static final Instant PAST = Instant.now().minusSeconds(3600);
    private static final Instant FUTURE = Instant.now().plusSeconds(3600);
    private static final List<String> ONE = List.of("clean");
    private static final List<String> BOTH = List.of("raw", "clean");

    private static String digest(Scope scope, List<String> keys, RepairEvidence provider)
    {
        return RepairEvidence.digest(scope.tenant(), scope.jobId(), scope.sourceRunId(), scope.approvalId(),
                scope.payloadSha256(), scope.clientId(), scope.businessDate(), keys, provider);
    }

    private static Proof proof(Scope scope, String key)
    {
        return new Proof(scope, key, true, true, INPUT, INPUT, OUTPUT, OUTPUT, PAST, FUTURE);
    }

    private static void unavailable(Executable operation)
    {
        var failure = assertThrows(WorkspaceApiException.class, operation);
        assertEquals(409, failure.status());
        assertEquals("REPAIR_EVIDENCE_UNAVAILABLE", failure.code());
        assertEquals(2, failure.body().size());
        assertFalse(failure.body().toString().contains("private"));
        assertNull(failure.getCause());
    }

    @Test
    void noInheritanceDoesNotNeedOrContactAnAdapter()
    {
        String fingerprint = RepairEvidence.digest("quality", "daily", "run-1", "approval-1", VERSION, "etl.service", DAY, List.of());
        assertEquals("8376e30d3ecc328815c74ea29e36da488558f50d90083070fd1f1edaf8c8496f", fingerprint);
        assertEquals(fingerprint, digest(SCOPE, List.of(), (scope, keys) -> { throw new AssertionError(); }));
        assertNotEquals(fingerprint, RepairEvidence.digest("quality", "daily", "run-1", "approval-1", VERSION, "etl.service", "", List.of()));
    }

    @Test
    void sortedBatchAndRenewedProofsProduceTheSameFingerprint()
    {
        var calls = new AtomicInteger();
        String original = digest(SCOPE, BOTH, (scope, keys) -> {
            calls.incrementAndGet();
            assertEquals(SCOPE, scope);
            assertEquals(List.of("clean", "raw"), keys);
            assertThrows(UnsupportedOperationException.class, () -> keys.add("other"));
            return List.of(proof(scope, "raw"), proof(scope, "clean"));
        });
        assertEquals(1, calls.get());
        assertEquals("b314e20dc6f75655597bb816447a4f5124cc196cfa5384e370b641c911b7c512", original);
        assertEquals(original, digest(SCOPE, BOTH.reversed(), (scope, keys) -> keys.stream().map(key ->
                new Proof(scope, key, true, true, INPUT, INPUT, OUTPUT, OUTPUT, PAST.minusSeconds(10), FUTURE.plusSeconds(20))).toList()));
        assertNotEquals(original, digest(SCOPE, ONE, (scope, keys) -> List.of(proof(scope, "clean"))));
        for (var pair : List.of(List.of(OUTPUT, OUTPUT), List.of(INPUT, INPUT))) {
            assertNotEquals(original, digest(SCOPE, BOTH, (scope, keys) -> List.of(proof(scope, "raw"),
                    new Proof(scope, "clean", true, true, pair.getFirst(), pair.getFirst(), pair.getLast(), pair.getLast(), PAST, FUTURE))));
        }
    }

    @Test
    void everyScopeFieldBindsBothProofAndFingerprint()
    {
        RepairEvidence adapter = (scope, keys) -> List.of(proof(scope, "clean"));
        String expected = digest(SCOPE, ONE, adapter);
        for (Scope other : List.of(
                new Scope("other", "daily", "run-1", "approval-1", VERSION, "etl.service", DAY),
                new Scope("quality", "other", "run-1", "approval-1", VERSION, "etl.service", DAY),
                new Scope("quality", "daily", "run-2", "approval-1", VERSION, "etl.service", DAY),
                new Scope("quality", "daily", "run-1", "approval-2", VERSION, "etl.service", DAY),
                new Scope("quality", "daily", "run-1", "approval-1", INPUT, "etl.service", DAY),
                new Scope("quality", "daily", "run-1", "approval-1", VERSION, "etl.other", DAY),
                new Scope("quality", "daily", "run-1", "approval-1", VERSION, "etl.service", ""))) {
            unavailable(() -> digest(SCOPE, ONE, (scope, keys) -> List.of(proof(other, "clean"))));
            assertNotEquals(expected, digest(other, ONE, adapter));
        }
    }

    @Test
    void acceptsOnlyTheExactRequiredAncestorSet()
    {
        var clean = proof(SCOPE, "clean");
        for (List<Proof> batch : List.of(List.<Proof>of(), List.of(clean), List.of(clean, clean),
                List.of(clean, proof(SCOPE, "other")), List.of(clean, proof(SCOPE, "raw"), proof(SCOPE, "other")))) {
            unavailable(() -> digest(SCOPE, BOTH, (s, keys) -> batch));
        }
        unavailable(() -> digest(SCOPE, ONE, (s, keys) -> null));
        unavailable(() -> digest(SCOPE, ONE, (s, keys) -> Collections.singletonList(null)));
        var calls = new AtomicInteger();
        RepairEvidence counted = (s, keys) -> { calls.incrementAndGet(); return List.of(clean); };
        unavailable(() -> digest(SCOPE, List.of("clean", "clean"), counted));
        unavailable(() -> digest(SCOPE, List.of("invalid-key"), counted));
        unavailable(() -> RepairEvidence.digest("quality", "daily", "run-1", "approval-1", VERSION, "", DAY, ONE, counted));
        unavailable(() -> RepairEvidence.digest("quality", "daily", "run-1", "approval-1", INPUT.toUpperCase(), "etl", DAY, ONE, counted));
        unavailable(() -> RepairEvidence.digest("quality", "daily", "run-1", "approval-1", VERSION, "etl", "2023-02-29", ONE, counted));
        assertEquals(0, calls.get());
    }

    @Test
    void rejectsStaleMissingMismatchedOrUnusableArtifacts()
    {
        for (Proof bad : List.of(
                new Proof(SCOPE, "clean", false, true, INPUT, INPUT, OUTPUT, OUTPUT, PAST, FUTURE),
                new Proof(SCOPE, "clean", true, false, INPUT, INPUT, OUTPUT, OUTPUT, PAST, FUTURE),
                new Proof(SCOPE, "clean", true, true, INPUT, VERSION, OUTPUT, OUTPUT, PAST, FUTURE),
                new Proof(SCOPE, "clean", true, true, INPUT, INPUT, OUTPUT, VERSION, PAST, FUTURE),
                new Proof(SCOPE, "clean", true, true, "", "", OUTPUT, OUTPUT, PAST, FUTURE),
                new Proof(SCOPE, "clean", true, true, INPUT, INPUT, "private", "private", PAST, FUTURE),
                new Proof(SCOPE, "clean", true, true, INPUT, INPUT, OUTPUT, OUTPUT, PAST, PAST),
                new Proof(SCOPE, "clean", true, true, INPUT, INPUT, OUTPUT, OUTPUT, FUTURE, FUTURE.plusSeconds(1)),
                new Proof(SCOPE, "clean", true, true, INPUT, INPUT, OUTPUT, OUTPUT, PAST, null))) {
            unavailable(() -> digest(SCOPE, ONE, (scope, keys) -> List.of(bad)));
        }
    }

    @Test
    void providerFailuresNeverEscapeOrFallBackToAnUnverifiedRepair()
    {
        unavailable(() -> digest(SCOPE, ONE, null));
        unavailable(() -> digest(SCOPE, ONE, (s, keys) -> { throw new ServiceConfigurationError("private"); }));
        unavailable(() -> digest(SCOPE, ONE, (s, keys) -> { throw WorkspaceApiException.notFound("private"); }));
        unavailable(() -> digest(SCOPE, ONE, (s, keys) -> { throw new java.io.IOException("private"); }));
        try {
            unavailable(() -> digest(SCOPE, ONE, (s, keys) -> { throw new InterruptedException("private"); }));
            assertTrue(Thread.currentThread().isInterrupted());
        }
        finally {
            Thread.interrupted();
        }
    }
}
