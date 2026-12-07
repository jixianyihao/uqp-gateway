package io.uqp.console.policy;

/**
 * A resource group as the gateway sees it (UqpModels.ResourceGroupMeta), with usage limits kept in seconds as stored.
 * Concurrency caps of 0 mean "no cap"; a null usage limit means "no limit"; a usage limit of 0 blocks everything.
 * Every group belongs to one tenant; a query is matched only against its own tenant's rules and default group.
 */
public record ResourceGroup(
        String name,
        String tenant,
        boolean isDefault,
        int maxConcurrency,
        int maxConcurrencyPerAccount,
        Long cpu1dSec,
        Long cpu7dSec,
        Long accountCpu1dSec,
        Long accountCpu7dSec,
        Long spark1dSec,
        Long spark7dSec,
        Long accountSpark1dSec,
        Long accountSpark7dSec,
        Integer trinoMaxRunTimeSec,
        Integer trinoMaxCpuTimeSec,
        Long trinoMaxScanBytes,
        Long trinoMaxMemoryBytes,
        Integer sparkMaxRunTimeSec,
        String trinoGroup,
        String sparkPool,
        Integer trinoMaxConcurrency,
        Integer trinoMaxConcurrencyPerAccount,
        Integer sparkMaxConcurrency,
        Integer sparkMaxConcurrencyPerAccount,
        Integer dbMaxConcurrency,
        Integer dbMaxConcurrencyPerAccount)
{
    public ResourceGroup(
            String name,
            String tenant,
            boolean isDefault,
            int maxConcurrency,
            int maxConcurrencyPerAccount,
            Long cpu1dSec,
            Long cpu7dSec,
            Long accountCpu1dSec,
            Long accountCpu7dSec,
            Long spark1dSec,
            Long spark7dSec,
            Long accountSpark1dSec,
            Long accountSpark7dSec,
            Integer trinoMaxRunTimeSec,
            Integer trinoMaxCpuTimeSec,
            Long trinoMaxScanBytes,
            Long trinoMaxMemoryBytes,
            Integer sparkMaxRunTimeSec,
            String trinoGroup,
            String sparkPool)
    {
        this(name, tenant, isDefault, maxConcurrency, maxConcurrencyPerAccount,
                cpu1dSec, cpu7dSec, accountCpu1dSec, accountCpu7dSec,
                spark1dSec, spark7dSec, accountSpark1dSec, accountSpark7dSec,
                trinoMaxRunTimeSec, trinoMaxCpuTimeSec, trinoMaxScanBytes, trinoMaxMemoryBytes,
                sparkMaxRunTimeSec, trinoGroup, sparkPool,
                null, null, null, null, null, null);
    }

    public int effectiveTrinoMaxConcurrency()
    {
        return trinoMaxConcurrency != null ? trinoMaxConcurrency : maxConcurrency;
    }

    public int effectiveTrinoMaxConcurrencyPerAccount()
    {
        return trinoMaxConcurrencyPerAccount != null ? trinoMaxConcurrencyPerAccount : maxConcurrencyPerAccount;
    }

    public int effectiveSparkMaxConcurrency()
    {
        return sparkMaxConcurrency != null ? sparkMaxConcurrency : maxConcurrency;
    }

    public int effectiveSparkMaxConcurrencyPerAccount()
    {
        return sparkMaxConcurrencyPerAccount != null ? sparkMaxConcurrencyPerAccount : maxConcurrencyPerAccount;
    }

    public int effectiveDbMaxConcurrency()
    {
        return dbMaxConcurrency != null ? dbMaxConcurrency : maxConcurrency;
    }

    public int effectiveDbMaxConcurrencyPerAccount()
    {
        return dbMaxConcurrencyPerAccount != null ? dbMaxConcurrencyPerAccount : maxConcurrencyPerAccount;
    }
}
