package io.uqp.workspace.support;

import io.uqp.workspace.WorkspaceApiException;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;

/**
 * Production outbound HTTP SSRF guard with DNS resolution and RFC1918/loopback/link-local/CGNAT/ULA blocking.
 * Private targets are blocked with HTTP 400 {@code SSRF_BLOCKED} unless explicitly allowed via {@code UQP_OUTBOUND_ALLOWLIST}.
 */
public final class OutboundUrlGuard
{
    private static volatile Set<String> configuredAllowlist = Set.of();

    private OutboundUrlGuard() {}

    public static void configureAllowlist(Set<String> allowlist)
    {
        configuredAllowlist = allowlist == null ? Set.of() : Set.copyOf(allowlist);
    }

    public static URI validate(String rawUrl)
    {
        return validate(rawUrl, configuredAllowlist);
    }

    @FunctionalInterface
    interface HostResolver
    {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    public static URI validate(String rawUrl, Set<String> allowlist)
    {
        return validate(rawUrl, allowlist, InetAddress::getAllByName);
    }

    static URI validate(String rawUrl, Set<String> allowlist, HostResolver resolver)
    {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw WorkspaceApiException.badRequest("INVALID_URL", "外部服务地址不能为空");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        }
        catch (IllegalArgumentException e) {
            throw WorkspaceApiException.badRequest("INVALID_URL", "服务地址格式不合法：" + e.getMessage());
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw WorkspaceApiException.badRequest("SSRF_BLOCKED", "仅允许 http 或 https 协议地址");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw WorkspaceApiException.badRequest("INVALID_URL", "服务地址缺少有效主机名");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if (lowerHost.startsWith("[") && lowerHost.endsWith("]")) {
            lowerHost = lowerHost.substring(1, lowerHost.length() - 1);
        }
        int zoneIdx = lowerHost.indexOf('%');
        if (zoneIdx >= 0) {
            lowerHost = lowerHost.substring(0, zoneIdx);
        }
        while (lowerHost.endsWith(".")) {
            lowerHost = lowerHost.substring(0, lowerHost.length() - 1);
        }
        if (lowerHost.isEmpty()) {
            throw WorkspaceApiException.badRequest("INVALID_URL", "服务地址缺少有效主机名");
        }
        // Cloud metadata endpoints are ALWAYS forbidden regardless of allowlist
        if (isCloudMetadataHost(lowerHost)) {
            throw WorkspaceApiException.badRequest("SSRF_BLOCKED", "目标地址命中云元数据/链路本地安全拦截规则");
        }

        if (isExplicitlyAllowed(lowerHost, allowlist)) {
            // Even for allowlisted hosts, verify any resolvable A/AAAA or numeric IP literal does not target cloud metadata.
            try {
                InetAddress[] resolved = resolver.resolve(lowerHost);
                if (resolved != null) {
                    for (InetAddress addr : resolved) {
                        if (isCloudMetadataAddress(addr)) {
                            throw WorkspaceApiException.badRequest("SSRF_BLOCKED", "目标地址解析命中云元数据/链路本地安全拦截规则");
                        }
                    }
                }
            }
            catch (UnknownHostException ignored) {
                // Allowlisted internal service names may resolve only inside the cluster network.
            }
            return uri;
        }

        if (lowerHost.equals("localhost") || lowerHost.endsWith(".localhost")
                || lowerHost.endsWith(".local") || lowerHost.endsWith(".internal")
                || lowerHost.endsWith(".svc") || lowerHost.endsWith(".cluster.local")
                || lowerHost.endsWith(".invalid")) {
            throw WorkspaceApiException.badRequest("SSRF_BLOCKED",
                    "目标内网或保留域名 " + host + " 不在出口白名单内，已被 SSRF 安全策略拦截");
        }

        // Resolve ALL DNS A/AAAA records and block any private/loopback/link-local/CGNAT/ULA/reserved address
        try {
            InetAddress[] resolved = resolver.resolve(lowerHost);
            if (resolved == null || resolved.length == 0) {
                throw WorkspaceApiException.badRequest("SSRF_BLOCKED",
                        "目标主机 " + host + " 未返回有效 DNS 解析结果，已被 SSRF 策略拦截");
            }
            for (InetAddress addr : resolved) {
                if (isPrivateOrSpecialAddress(addr) || isCloudMetadataAddress(addr)) {
                    throw WorkspaceApiException.badRequest("SSRF_BLOCKED",
                            "目标主机 " + host + " 解析到内网/回环/保留 IP 段，已被 SSRF 安全策略拦截（如需放行请管理员配置 UQP_OUTBOUND_ALLOWLIST）");
                }
            }
        }
        catch (WorkspaceApiException e) {
            throw e;
        }
        catch (UnknownHostException e) {
            // Fail-closed when DNS cannot resolve an un-allowlisted host (prevents split-horizon / DNS rebinding bypass)
            throw WorkspaceApiException.badRequest("SSRF_BLOCKED",
                    "目标主机 " + host + " 无法完成安全 DNS 解析且不在出口白名单内，已被 SSRF 策略拦截");
        }
        return uri;
    }

    private static boolean isCloudMetadataHost(String lowerHost)
    {
        return lowerHost.equals("metadata.google.internal")
                || lowerHost.equals("metadata.goog")
                || lowerHost.equals("metadata")
                || lowerHost.equals("instance-data")
                || lowerHost.equals("instance-data.ec2.internal")
                || lowerHost.equals("0.0.0.0")
                || lowerHost.startsWith("169.254.")
                || lowerHost.startsWith("fd00:ec2::");
    }

    static boolean isCloudMetadataAddress(InetAddress addr)
    {
        if (addr.isAnyLocalAddress() || addr.isLinkLocalAddress()) {
            return true;
        }
        byte[] b = addr.getAddress();
        if (addr instanceof Inet4Address && b.length == 4) {
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            return b0 == 0 || (b0 == 169 && b1 == 254);
        }
        if (addr instanceof Inet6Address && b.length == 16) {
            // AWS EC2 IPv6 IMDS fd00:ec2::254 (fd00:0ec2::/32)
            return (b[0] & 0xFF) == 0xFD && b[1] == 0x00 && (b[2] & 0xFF) == 0x0E && (b[3] & 0xFF) == 0xC2;
        }
        return false;
    }

    static boolean isPrivateOrSpecialAddress(InetAddress addr)
    {
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] b = addr.getAddress();
        if (addr instanceof Inet4Address && b.length == 4) {
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            // 0.0.0.0/8, 100.64.0.0/10 (CGNAT), 198.18.0.0/15 (RFC 2544 / proxy TUN fake-IP), 240.0.0.0/4 (reserved)
            if (b0 == 0
                    || (b0 == 100 && (b1 & 0xC0) == 64)
                    || (b0 == 198 && (b1 & 0xFE) == 18)
                    || b0 >= 240) {
                return true;
            }
        }
        if (addr instanceof Inet6Address && b.length == 16) {
            int first = b[0] & 0xFF;
            // fc00::/7 Unique Local Addresses (ULA)
            if ((first & 0xFE) == 0xFC) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExplicitlyAllowed(String lowerHost, Set<String> allowlist)
    {
        if (allowlist == null || allowlist.isEmpty()) {
            return false;
        }
        for (String entry : allowlist) {
            if (entry == null || entry.isBlank()) continue;
            String rule = entry.trim().toLowerCase(Locale.ROOT);
            if (rule.equals(lowerHost)) {
                return true;
            }
            if (rule.startsWith(".") && lowerHost.endsWith(rule)) {
                return true;
            }
            if (rule.startsWith("*.") && lowerHost.endsWith(rule.substring(1))) {
                return true;
            }
        }
        return false;
    }

    public static String maskSecretHint(String rawSecret)
    {
        if (rawSecret == null || rawSecret.isBlank()) {
            return "";
        }
        String t = rawSecret.trim();
        if (t.length() <= 8) {
            return "****";
        }
        return t.substring(0, 4) + "..." + t.substring(t.length() - 4);
    }
}
