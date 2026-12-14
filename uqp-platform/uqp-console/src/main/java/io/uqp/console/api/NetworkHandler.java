package io.uqp.console.api;

import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.validation.Cidr;
import io.uqp.console.validation.OneOf;
import io.uqp.console.validation.ValidCidr;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;

/**
 * 入口允许网段: the source networks each entry (analytic / serving gateway) accepts standard-level tokens from.
 * An entry with no network at all admits no standard token, so the last network of an entry cannot be removed here
 * (that would lock every standard token out of the entry). The console's own calls to the analytic gateway are not
 * subject to this list.
 */
public final class NetworkHandler
{
    private record AddInput(
            @NotBlank(message = "入口不能为空")
            @Size(max = 16, message = "入口最多 16 个字符")
            @OneOf(value = {"analytic"}, message = "入口仅支持 analytic")
            String entry,
            @NotBlank(message = "网段不能为空")
            @Size(max = 64, message = "网段最多 64 个字符")
            @ValidCidr
            String cidr) {}

    private record EntryParam(
            @NotBlank(message = "入口仅支持 analytic")
            @OneOf(value = {"analytic"}, message = "入口仅支持 analytic")
            String entry) {}

    private final Jdbi jdbi;
    private final AuditLog audit;

    public NetworkHandler(Jdbi jdbi, AuditLog audit)
    {
        this.jdbi = jdbi;
        this.audit = audit;
    }

    public void register(Router router, Restorers restorers)
    {
        router.get("/api/v1/allowed-networks", PLATFORM_ADMIN, this::list)
                .post("/api/v1/allowed-networks", PLATFORM_ADMIN, this::add)
                .delete("/api/v1/allowed-networks", PLATFORM_ADMIN, this::remove);
        restorers.registerPlatform("allowed-network", Set.of("CREATE", "DELETE"), (h, user, id, value) -> {
            String[] key = id.split("/", 2);
            if (key.length != 2) {
                throw ApiException.conflict("NOT_RESTORABLE", "这条记录的编号看不懂：" + id);
            }
            if (!"analytic".equalsIgnoreCase(key[0])) {
                throw ApiException.conflict("NOT_RESTORABLE", "已退役入口不再支持撤销恢复：" + key[0]);
            }
            boolean present = h.createQuery("SELECT 1 FROM uqp_allowed_network WHERE entry = :e AND cidr = :c")
                    .bind("e", key[0]).bind("c", key[1]).mapTo(Integer.class).findOne().isPresent();
            if (value == null && present) {
                remove(h, user, key[0], key[1]);
            }
            else if (value != null && !present) {
                add(h, user, key[0], key[1]);
            }
        });
    }

    private Object list(Request req)
    {
        return jdbi.withHandle(h -> Map.of("allowedNetworks",
                h.createQuery("SELECT entry, cidr FROM uqp_allowed_network WHERE entry = 'analytic' ORDER BY entry, cidr")
                        .mapToMap()
                        .map(r -> json(r.get("entry").toString(), r.get("cidr").toString()))
                        .list()));
    }

    private Object add(Request req)
            throws IOException
    {
        AddInput in = Validation.bind(req.json(), AddInput.class);
        String entry = in.entry().toLowerCase(Locale.ROOT);
        String cidr = Cidr.normalize(in.cidr()).orElseThrow();
        return jdbi.inTransaction(h -> add(h, req.user(), entry, cidr));
    }

    Map<String, Object> add(Handle h, ConsoleUser user, String entry, String cidr)
    {
        user.requirePlatformAdmin("设置入口允许网段");
        int inserted = h.createUpdate("INSERT INTO uqp_allowed_network (entry, cidr) VALUES (:entry, :cidr) ON CONFLICT (entry, cidr) DO NOTHING")
                .bind("entry", entry)
                .bind("cidr", cidr)
                .execute();
        if (inserted > 0) {
            audit.record(h, user.account(), "CREATE", "allowed-network", entry + "/" + cidr, AuditLog.change(null, json(entry, cidr)));
        }
        Map<String, Object> out = new LinkedHashMap<>(json(entry, cidr));
        out.put("status", "ok");
        return out;
    }

    private Object remove(Request req)
    {
        String entry = Validation.validate(new EntryParam(req.query("entry"))).entry().toLowerCase(Locale.ROOT);
        String given = req.query("cidr");
        if (given == null) {
            throw ApiException.invalid("cidr", "请指明要删除的网段");
        }
        return jdbi.inTransaction(h -> remove(h, req.user(), entry, given));
    }

    Map<String, Object> remove(Handle h, ConsoleUser user, String entry, String given)
    {
        user.requirePlatformAdmin("设置入口允许网段");
        Optional<String> normalized = Cidr.normalize(given);
        List<String> stored = h.createQuery("SELECT cidr FROM uqp_allowed_network WHERE entry = :entry ORDER BY cidr FOR UPDATE")
                .bind("entry", entry)
                .mapTo(String.class)
                .list();
        String target = stored.stream()
                .filter(c -> c.equals(given) || normalized.map(c::equals).orElse(false))
                .findFirst()
                .orElseThrow(() -> ApiException.notFound(entryName(entry) + "里没有网段 " + given));
        if (stored.size() == 1) {
            throw ApiException.invalid("cidr", lastNetworkMessage(entry));
        }
        h.createUpdate("DELETE FROM uqp_allowed_network WHERE entry = :entry AND cidr = :cidr")
                .bind("entry", entry)
                .bind("cidr", target)
                .execute();
        audit.record(h, user.account(), "DELETE", "allowed-network", entry + "/" + target, AuditLog.change(json(entry, target), null));
        Map<String, Object> out = new LinkedHashMap<>(json(entry, target));
        out.put("status", "ok");
        return out;
    }

    private static Map<String, Object> json(String entry, String cidr)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("entry", entry);
        m.put("cidr", cidr);
        return m;
    }

    /** Why the last network of an entry stays: an empty list admits nobody (UqpAuthService). */
    static String lastNetworkMessage(String entry)
    {
        return "这是" + entryName(entry) + "的最后一个网段。列表空了网关就不再放行任何普通 token（受信 token 不受影响），"
                + "所以不能删。要换网段，请先添加新网段，再删这一条";
    }

    private static String entryName(String entry)
    {
        return "分析入口";
    }
}
