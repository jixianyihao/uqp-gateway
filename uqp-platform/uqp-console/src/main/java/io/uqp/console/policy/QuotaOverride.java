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
        Instant expiresAt) {}
