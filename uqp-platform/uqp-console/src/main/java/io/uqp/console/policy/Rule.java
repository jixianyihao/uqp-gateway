package io.uqp.console.policy;

import java.util.List;

/**
 * A grouping rule (UqpModels.RgRuleMeta). Fields are ANDed, values inside one field are ORed, an empty list matches
 * anything.
 */
public record Rule(
        long id,
        int priority,
        String resourceGroup,
        List<String> accounts,
        List<String> dataRoles,
        List<String> depts,
        List<String> workloads,
        List<String> dataSources,
        List<String> timeWindows)
{
    public Rule
    {
        accounts = List.copyOf(accounts);
        dataRoles = List.copyOf(dataRoles);
        depts = List.copyOf(depts);
        workloads = List.copyOf(workloads);
        dataSources = List.copyOf(dataSources);
        timeWindows = List.copyOf(timeWindows);
    }
}
