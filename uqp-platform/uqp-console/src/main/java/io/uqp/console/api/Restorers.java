package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.auth.ConsoleUser;
import org.jdbi.v3.core.Handle;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Rollback per object (LLD 6.4): for each kind of object, how to put it back to its value before a change in the
 * change log. Each handler registers its own, built on its normal save path, so the usual permission and save checks
 * run: whoever may edit the object may restore it.
 */
public final class Restorers
{
    public static final Set<String> ALL_CHANGES = Set.of("CREATE", "UPDATE", "DELETE");

    /** Puts one object back to an earlier value. */
    @FunctionalInterface
    public interface Restorer
    {
        /**
         * @param targetId the object's id as the change log names it
         * @param value the object as it was before the chosen change (API shape); null when that change created it,
         *         so restoring removes it
         */
        void restore(Handle h, ConsoleUser user, String targetId, JsonNode value);
    }

    /**
     * @param actions the kinds of change that can be undone (an object without a delete path cannot undo its creation)
     * @param platformOnly only platform admins may edit this kind of object; tenant admins' rights are checked by the
     *         save path itself
     */
    public record Entry(Set<String> actions, boolean platformOnly, Restorer restorer) {}

    private final Map<String, Entry> byType = new TreeMap<>();

    /** A kind of object tenant admins edit too; its save path checks the tenant. */
    public void register(String targetType, Set<String> actions, Restorer restorer)
    {
        byType.put(targetType, new Entry(Set.copyOf(actions), false, restorer));
    }

    /** A kind of object only platform admins edit. */
    public void registerPlatform(String targetType, Set<String> actions, Restorer restorer)
    {
        byType.put(targetType, new Entry(Set.copyOf(actions), true, restorer));
    }

    public Optional<Entry> forType(String targetType)
    {
        return Optional.ofNullable(byType.get(targetType));
    }

    public Set<String> types()
    {
        return Set.copyOf(byType.keySet());
    }
}
