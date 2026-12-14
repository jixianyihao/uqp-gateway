package io.uqp.workspace.domain;

import io.uqp.workspace.domain.engineering.EngineeringService;
import io.uqp.workspace.domain.engineering.JobTaskPreflight;
import io.uqp.workspace.domain.governance.ApprovalService;
import io.uqp.workspace.domain.governance.JobRunPolicy;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Executable;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;

/** Protect the constructor graph and reject reintroducing a reverse dependency through setter injection. */
class JobServiceDependenciesTest
{
    @Test
    void preflightAndApprovalsDoNotDependOnTheirCallers()
    {
        forbidDependencies(JobTaskPreflight.class, Set.of(ApprovalService.class, JobRunPolicy.class, EngineeringService.class));
        forbidDependencies(ApprovalService.class, Set.of(JobRunPolicy.class, EngineeringService.class));
        forbidDependencies(JobRunPolicy.class, Set.of(EngineeringService.class));
    }

    private static void forbidDependencies(Class<?> service, Set<Class<?>> forbidden)
    {
        for (var field : service.getDeclaredFields()) {
            assertFalse(forbidden.contains(field.getType()), field::toString);
        }
        Stream<Executable> injections = Stream.concat(
                Arrays.stream(service.getDeclaredConstructors()), Arrays.stream(service.getDeclaredMethods()));
        injections.forEach(injection -> {
            for (Class<?> dependency : injection.getParameterTypes()) {
                assertFalse(forbidden.contains(dependency), injection::toString);
            }
        });
    }
}
