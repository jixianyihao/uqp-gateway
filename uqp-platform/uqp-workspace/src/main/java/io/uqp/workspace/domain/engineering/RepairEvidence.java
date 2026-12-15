package io.uqp.workspace.domain.engineering;

import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.domain.governance.ApprovalStore;

import java.time.Instant;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Enterprise integration point for reusing successful ancestor outputs during a partial repair.
 * Install exactly one trusted implementation via ServiceLoader. Never use the caller's credentials.
 */
@FunctionalInterface
public interface RepairEvidence
{
    /** sourceRunId is the original Workspace run ID. An empty businessDate means no date parameter. */
    record Scope(String tenant, String jobId, String sourceRunId, String approvalId,
            String payloadSha256, String clientId, String businessDate)
    {
        @Override
        public String toString()
        {
            return "RepairEvidence.Scope[redacted]";
        }
    }

    /** Bind to the observed execution, not a copy of the request. Validity is [validFrom, validUntil). */
    record Proof(Scope scope, String taskKey, boolean succeeded, boolean reusable,
            String originalInputSha256, String currentInputSha256,
            String originalOutputSha256, String currentOutputSha256, Instant validFrom, Instant validUntil)
    {
        @Override
        public String toString()
        {
            return "RepairEvidence.Proof[redacted]";
        }
    }

    /**
     * Read a fresh, authoritative batch under a service identity. Return one proof per requested key.
     * Verify the execution manifest, input versions, output existence and continued availability.
     * Time out or reject when uncertain. No SQL, paths, row contents, secrets or log output.
     */
    List<Proof> inspect(Scope scope, List<String> inheritedKeys) throws Exception;

    public static String digest(String tenant, String jobId, String sourceRunId, String approvalId,
            String payloadSha256, String clientId, String businessDate, List<String> inheritedKeys)
    {
        return digest(tenant, jobId, sourceRunId, approvalId, payloadSha256, clientId, businessDate, inheritedKeys,
                (scope, keys) -> {
                    var providers = ServiceLoader.load(RepairEvidence.class, RepairEvidence.class.getClassLoader())
                            .stream().limit(2).toList();
                    if (providers.size() != 1) throw unavailable();
                    return providers.getFirst().get().inspect(scope, keys);
                });
    }

    /** Explicit provider for contract tests. Production callers use the service-discovery overload. */
    static String digest(String tenant, String jobId, String sourceRunId, String approvalId,
            String payloadSha256, String clientId, String businessDate, List<String> inheritedKeys, RepairEvidence provider)
    {
        try {
            var scope = new Scope(tenant, jobId, sourceRunId, approvalId, payloadSha256, clientId, businessDate);
            if (!identifier(tenant, 32) || !identifier(jobId, 40) || !identifier(sourceRunId, 40)
                    || !identifier(approvalId, 64) || !identifier(clientId, 128) || !sha(payloadSha256)
                    || businessDate == null || (!businessDate.isEmpty() && JobBusinessDate.tryParse(businessDate) == null)) {
                throw unavailable();
            }
            var keys = new TreeSet<String>();
            for (String key : inheritedKeys) {
                if (!JobGraph.validKey(key) || !keys.add(key)) throw unavailable();
            }
            // No inherited output means no need to discover, instantiate or contact a provider.
            List<Proof> proofs = keys.isEmpty() ? List.of() : List.copyOf(provider.inspect(scope, List.copyOf(keys)));
            if (proofs.size() != keys.size()) throw unavailable();
            var manifests = new TreeMap<String, List<String>>();
            Instant now = Instant.now();
            for (Proof proof : proofs) {
                if (!scope.equals(proof.scope()) || !keys.remove(proof.taskKey())
                        || !proof.succeeded() || !proof.reusable()
                        || proof.validFrom() == null || proof.validUntil() == null
                        || now.isBefore(proof.validFrom()) || !now.isBefore(proof.validUntil())
                        || !sha(proof.originalInputSha256()) || !proof.originalInputSha256().equals(proof.currentInputSha256())
                        || !sha(proof.originalOutputSha256()) || !proof.originalOutputSha256().equals(proof.currentOutputSha256())) {
                    throw unavailable();
                }
                manifests.put(proof.taskKey(), List.of(proof.originalInputSha256(), proof.originalOutputSha256()));
            }
            // The validity window gates acceptance, but renewal alone must not change a repair's identity.
            return ApprovalStore.sha256Hex(ApprovalStore.canonicalJson(List.of("uqp-repair-evidence-v1",
                    tenant, jobId, sourceRunId, approvalId, payloadSha256, clientId, businessDate, manifests)));
        }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
        catch (Exception | ServiceConfigurationError | LinkageError | AssertionError failure) {
            throw unavailable();
        }
    }

    private static boolean identifier(String value, int limit)
    {
        return value != null && !value.isBlank() && value.length() <= limit && value.equals(value.strip())
                && value.chars().noneMatch(Character::isISOControl);
    }

    private static boolean sha(String value)
    {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private static WorkspaceApiException unavailable()
    {
        return new WorkspaceApiException(409, "REPAIR_EVIDENCE_UNAVAILABLE", "无法核实全部上游输入和成功产物，暂不可局部修复");
    }
}
