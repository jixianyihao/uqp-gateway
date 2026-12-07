package io.uqp.console.policy;

import java.time.Instant;

/**
 * A temporary raise (UqpModels.QuotaOverrideMeta) with its row id. A null account means the whole group; null values
 * leave the group's value unchanged.
 */
public record QuotaOverride(
        long id,
        String resourceGroup,
        String account,
        Integer maxConcurrency,
        Integer maxConcurrencyPerAccount,
        Long cpu1dSec,
        Long cpu7dSec,
        Long spark1dSec,
        Long spark7dSec,
        Instant expiresAt,
        Integer trinoMaxConcurrency,
        Integer trinoMaxConcurrencyPerAccount,
        Integer sparkMaxConcurrency,
        Integer sparkMaxConcurrencyPerAccount,
        Integer dbMaxConcurrency,
        Integer dbMaxConcurrencyPerAccount)
{
    public QuotaOverride(
            long id,
            String resourceGroup,
            String account,
            Integer maxConcurrency,
            Integer maxConcurrencyPerAccount,
            Long cpu1dSec,
            Long cpu7dSec,
            Long spark1dSec,
            Long spark7dSec,
            Instant expiresAt)
    {
        this(id, resourceGroup, account, maxConcurrency, maxConcurrencyPerAccount,
                cpu1dSec, cpu7dSec, spark1dSec, spark7dSec, expiresAt,
                null, null, null, null, null, null);
    }
}
