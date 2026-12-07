package io.uqp.console.http;

import inet.ipaddr.IPAddress;
import inet.ipaddr.IPAddressString;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Outbound HTTP/TCP safety helpers: bounded response body reading (to prevent JVM OOM from huge upstream responses)
 * and cloud-metadata SSRF filtering (blocking link-local cloud metadata endpoints such as {@code 169.254.169.254}
 * while permitting internal intranet, private, loopback, and Kubernetes service hosts).
 */
public final class SafeOutboundHttp
{
    private static final Set<String> BLOCKED_METADATA_HOSTS = Set.of(
            "metadata",
            "metadata.google.internal",
            "metadata.goog",
            "instance-data",
            "instance-data.ec2.internal");

    /** AWS IMDS IPv6 link-local metadata address {@code fd00:ec2::254}. */
    private static final byte[] AWS_IPV6_METADATA = new byte[] {
            (byte) 0xFD, 0x00, 0x0E, (byte) 0xC2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02, 0x54
    };

    private SafeOutboundHttp() {}

    /**
     * A {@link HttpResponse.BodyHandler} that reads at most {@code maxBytes} bytes as UTF-8 and aborts the stream
     * immediately with an {@link IOException} if the upstream response exceeds the limit.
     */
    public static HttpResponse.BodyHandler<String> boundedString(int maxBytes)
    {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        return responseInfo -> {
            long contentLength = responseInfo.headers().firstValueAsLong("content-length").orElse(-1L);
            if (contentLength > maxBytes) {
                return new RejectingSubscriber(maxBytes, contentLength);
            }
            return new BoundedStringSubscriber(maxBytes);
        };
    }

    /**
     * Validates an HTTP/HTTPS URI and ensures its target does not point to cloud metadata endpoints.
     *
     * @throws IllegalArgumentException when the scheme is invalid or the host/resolved IP is cloud metadata
     */
    public static InetAddress validateOutboundUri(URI uri)
    {
        if (uri == null) {
            throw new IllegalArgumentException("目标地址不能为空");
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("目标地址协议只能是 http 或 https");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("目标地址缺少有效主机名");
        }
        return validateOutboundTarget(host);
    }

    /**
     * Static/pre-resolution check for config save paths: blocks cloud metadata hostnames and IP literals immediately,
     * and if DNS resolves, verifies none of the resolved IPs is cloud metadata (allows unresolved internal DNS names
     * at save time; they are checked again before connecting).
     */
    public static void validateOutboundHostSyntaxOrResolved(String host)
    {
        String normalized = normalizeHost(host);
        checkBlockedHostName(normalized);
        IPAddress literal = parseIpLiteral(normalized);
        if (literal != null) {
            validateInetAddress(literal.toInetAddress());
            return;
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(normalized)) {
                validateInetAddress(address);
            }
        }
        catch (UnknownHostException ignored) {
            // Unresolved internal hostname at config-save time; request-time validation will resolve and check before connecting.
        }
    }

    /**
     * Validates an outbound target host: blocks cloud metadata hostnames and link-local metadata IP ranges
     * ({@code 169.254.0.0/16}, including {@code 169.254.169.254} and IPv4-mapped IPv6 variants, plus {@code fd00:ec2::254}),
     * while allowing intranet, private, loopback, and Kubernetes service hosts.
     *
     * @return the first validated {@link InetAddress}
     * @throws IllegalArgumentException if the host or any resolved IP is a cloud metadata address or unresolvable
     */
    public static InetAddress validateOutboundTarget(String host)
    {
        String normalized = normalizeHost(host);
        checkBlockedHostName(normalized);
        IPAddress literal = parseIpLiteral(normalized);
        if (literal != null) {
            InetAddress addr = literal.toInetAddress();
            validateInetAddress(addr);
            return addr;
        }
        InetAddress[] resolved;
        try {
            resolved = InetAddress.getAllByName(normalized);
        }
        catch (UnknownHostException e) {
            throw new IllegalArgumentException("无法解析目标主机名");
        }
        if (resolved == null || resolved.length == 0) {
            throw new IllegalArgumentException("无法解析目标主机名");
        }
        for (InetAddress address : resolved) {
            validateInetAddress(address);
        }
        return resolved[0];
    }

    static void validateInetAddress(InetAddress address)
    {
        if (address == null) {
            throw new IllegalArgumentException("目标地址无效");
        }
        if (isCloudMetadataAddress(address.getAddress())) {
            throw new IllegalArgumentException("不允许访问云元数据地址（169.254.0.0/16）");
        }
    }

    private static String normalizeHost(String host)
    {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("目标主机不能为空");
        }
        String s = host.trim();
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
            s = s.substring(1, s.length() - 1);
        }
        int zoneIdx = s.indexOf('%');
        if (zoneIdx >= 0) {
            s = s.substring(0, zoneIdx);
        }
        while (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        s = s.toLowerCase(Locale.ROOT);
        if (s.isEmpty()) {
            throw new IllegalArgumentException("目标主机不能为空");
        }
        return s;
    }

    private static void checkBlockedHostName(String host)
    {
        if (BLOCKED_METADATA_HOSTS.contains(host)) {
            throw new IllegalArgumentException("不允许访问云元数据服务地址");
        }
    }

    private static IPAddress parseIpLiteral(String host)
    {
        IPAddressString str = new IPAddressString(host);
        if (!str.isIPAddress()) {
            return null;
        }
        IPAddress addr = str.getAddress();
        if (addr == null || addr.isPrefixed()) {
            return null;
        }
        return addr;
    }

    private static boolean isCloudMetadataAddress(byte[] raw)
    {
        byte[] v4 = extractIpv4Bytes(raw);
        if (v4 != null) {
            // Link-local metadata range 169.254.0.0/16 (AWS/GCP/Azure/OpenStack IMDS 169.254.169.254, ECS 169.254.170.2).
            return (v4[0] & 0xFF) == 169 && (v4[1] & 0xFF) == 254;
        }
        return java.util.Arrays.equals(raw, AWS_IPV6_METADATA);
    }

    /** Returns the 4 IPv4 bytes for an IPv4 address or IPv4-mapped IPv6 address (::ffff:a.b.c.d), else null. */
    private static byte[] extractIpv4Bytes(byte[] raw)
    {
        if (raw.length == 4) {
            return raw;
        }
        if (raw.length == 16) {
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) {
                    return null;
                }
            }
            if ((raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF) {
                return new byte[] {raw[12], raw[13], raw[14], raw[15]};
            }
        }
        return null;
    }

    private static final class RejectingSubscriber
            implements HttpResponse.BodySubscriber<String>
    {
        private final CompletableFuture<String> result = new CompletableFuture<>();

        RejectingSubscriber(int maxBytes, long actual)
        {
            result.completeExceptionally(new IOException("Upstream response body (" + actual + " bytes) exceeds limit of " + maxBytes + " bytes"));
        }

        @Override
        public CompletionStage<String> getBody()
        {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription)
        {
            subscription.cancel();
        }

        @Override
        public void onNext(List<ByteBuffer> item) {}

        @Override
        public void onError(Throwable throwable) {}

        @Override
        public void onComplete() {}
    }

    private static final class BoundedStringSubscriber
            implements HttpResponse.BodySubscriber<String>
    {
        private final int maxBytes;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final CompletableFuture<String> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private int totalBytes;
        private boolean failed;

        BoundedStringSubscriber(int maxBytes)
        {
            this.maxBytes = maxBytes;
        }

        @Override
        public CompletionStage<String> getBody()
        {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription)
        {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> items)
        {
            if (failed) {
                return;
            }
            for (ByteBuffer buf : items) {
                int remaining = buf.remaining();
                if (remaining == 0) {
                    continue;
                }
                if ((long) totalBytes + remaining > maxBytes) {
                    failed = true;
                    if (subscription != null) {
                        subscription.cancel();
                    }
                    result.completeExceptionally(new IOException("Upstream response body exceeded limit of " + maxBytes + " bytes"));
                    return;
                }
                byte[] chunk = new byte[remaining];
                buf.get(chunk);
                buffer.write(chunk, 0, remaining);
                totalBytes += remaining;
            }
            if (subscription != null) {
                subscription.request(1);
            }
        }

        @Override
        public void onError(Throwable throwable)
        {
            if (!failed) {
                failed = true;
                result.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete()
        {
            if (!failed) {
                result.complete(buffer.toString(StandardCharsets.UTF_8));
            }
        }
    }
}
