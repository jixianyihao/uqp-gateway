/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.uqp.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import inet.ipaddr.AddressStringParameters.RangeParameters;
import inet.ipaddr.IPAddress;
import inet.ipaddr.IPAddressString;
import inet.ipaddr.IPAddressStringParameters;
import inet.ipaddr.ipv6.IPv6Address;

import java.net.InetAddress;
import java.util.List;
import java.util.Optional;

/**
 * Matches IP literals against CIDR lists with the IPAddress library. Only literals are parsed (never DNS), and a malformed
 * CIDR matches nothing.
 */
public final class CidrMatcher
{
    private static final IPAddressStringParameters PARSE_OPTIONS = parseOptions();
    private static final IPAddress IPV4_LOOPBACK = new IPAddressString("127.0.0.1", PARSE_OPTIONS).getAddress();
    private static final ParsedIp IPV4_LOOPBACK_PARSED = new ParsedIp(IPV4_LOOPBACK.getBytes(), IPV4_LOOPBACK.toInetAddress());

    private static final Cache<String, Optional<CidrBlock>> CIDR_CACHE = Caffeine.newBuilder()
            .maximumSize(4_096)
            .build();
    private static final Cache<String, Optional<ParsedIp>> IP_CACHE = Caffeine.newBuilder()
            .maximumSize(8_192)
            .build();

    private record ParsedIp(byte[] bytes, InetAddress inetAddress) {}

    private record CidrBlock(byte[] network, int prefixLength, boolean matchAll)
    {
        boolean contains(byte[] address)
        {
            if (matchAll) {
                return true;
            }
            if (address.length != network.length) {
                return false;
            }
            int fullBytes = prefixLength >>> 3;
            for (int i = 0; i < fullBytes; i++) {
                if (address[i] != network[i]) {
                    return false;
                }
            }
            int remBits = prefixLength & 7;
            if (remBits != 0) {
                int mask = (0xFF << (8 - remBits)) & 0xFF;
                return (address[fullBytes] & mask) == (network[fullBytes] & mask);
            }
            return true;
        }
    }

    private CidrMatcher() {}

    /**
     * The console's parser settings: plain IPv4/IPv6 literals with an optional prefix length. Refused: leading zeros in
     * IPv4 ({@code 010}), inet_aton forms ({@code 10.1.2}, hex, octal, a single number), masks, ranges, wildcards,
     * {@code *}, zones, binary and base 85.
     */
    private static IPAddressStringParameters parseOptions()
    {
        IPAddressStringParameters.Builder builder = new IPAddressStringParameters.Builder()
                .allowEmpty(false)
                .allowAll(false)
                .allowSingleSegment(false)
                .allowPrefixOnly(false)
                .allowMask(false)
                .allowWildcardedSeparator(false)
                .setRangeOptions(RangeParameters.NO_RANGE)
                .allow_inet_aton(false);
        builder.getIPv4AddressParametersBuilder()
                .allowLeadingZeros(false)
                .allowBinary(false);
        builder.getIPv6AddressParametersBuilder()
                .allowUnlimitedLeadingZeros(false)
                .allowZone(false)
                .allowBinary(false)
                .allowBase85(false)
                .getEmbeddedIPv4AddressParametersBuilder()
                .allowLeadingZeros(false)
                .allowBinary(false);
        return builder.toParams();
    }

    public static boolean matchesAny(String ip, List<String> cidrs)
    {
        if (cidrs == null || cidrs.isEmpty()) {
            return false;
        }
        Optional<ParsedIp> address = parseAddressCached(ip);
        if (address.isEmpty()) {
            return false;
        }
        byte[] addrBytes = address.get().bytes();
        for (String cidr : cidrs) {
            if (matches(addrBytes, cidr)) {
                return true;
            }
        }
        return false;
    }

    public static boolean matches(String ip, String cidr)
    {
        Optional<ParsedIp> address = parseAddressCached(ip);
        return address.isPresent() && matches(address.get().bytes(), cidr);
    }

    /**
     * Parses an IPv4 or IPv6 literal, IPv6 also in brackets; empty for anything else, such as a host name.
     * IPv6 loopback counts as 127.0.0.1, and an IPv4-mapped IPv6 address as its IPv4 address.
     */
    public static Optional<InetAddress> parseIp(String text)
    {
        return parseAddressCached(text).map(ParsedIp::inetAddress);
    }

    /**
     * True for an IP literal with an optional prefix length within the address size (0-32 or 0-128).
     */
    public static boolean isValidCidr(String text)
    {
        return parseCidrCached(text).isPresent();
    }

    private static Optional<ParsedIp> parseAddressCached(String text)
    {
        if (text == null) {
            return Optional.empty();
        }
        return IP_CACHE.get(text, CidrMatcher::parseAddress);
    }

    private static Optional<ParsedIp> parseAddress(String text)
    {
        String trimmed = text.trim();
        // Jetty 12's getRemoteAddr() reports an IPv6 peer as "[2001:db8::1]"
        if (trimmed.length() > 2 && trimmed.charAt(0) == '[' && trimmed.charAt(trimmed.length() - 1) == ']') {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        IPAddress address = new IPAddressString(trimmed, PARSE_OPTIONS).getAddress();
        if (address == null || address.isPrefixed()) {
            return Optional.empty();
        }
        if (address.isIPv6()) {
            IPv6Address ipv6 = address.toIPv6();
            if (ipv6.isLoopback()) {
                return Optional.of(IPV4_LOOPBACK_PARSED);
            }
            if (ipv6.isIPv4Mapped()) {
                IPAddress v4 = ipv6.getEmbeddedIPv4Address();
                return Optional.of(new ParsedIp(v4.getBytes(), v4.toInetAddress()));
            }
        }
        return Optional.of(new ParsedIp(address.getBytes(), address.toInetAddress()));
    }

    private static boolean matches(byte[] addressBytes, String cidr)
    {
        Optional<CidrBlock> block = parseCidrCached(cidr);
        return block.isPresent() && block.get().contains(addressBytes);
    }

    private static Optional<CidrBlock> parseCidrCached(String text)
    {
        if (text == null) {
            return Optional.empty();
        }
        return CIDR_CACHE.get(text, CidrMatcher::parseCidr);
    }

    /**
     * The CIDR as a block with its host bits ignored (10.1.2.3/8 is 10.0.0.0/8); a bare address is that one host.
     */
    private static Optional<CidrBlock> parseCidr(String text)
    {
        IPAddress cidr = new IPAddressString(text.trim(), PARSE_OPTIONS).getAddress();
        // Refused like the console does: a client's ::ffff:a.b.c.d is read as IPv4, so such an entry could never match
        if (cidr == null || (cidr.isIPv6() && cidr.toIPv6().isIPv4Mapped())) {
            return Optional.empty();
        }
        IPAddress block = cidr.toPrefixBlock();
        boolean matchAll = block.isPrefixed() && block.getNetworkPrefixLength() == 0;
        int prefixLength = block.isPrefixed() ? block.getNetworkPrefixLength() : block.getBitCount();
        return Optional.of(new CidrBlock(block.getLower().getBytes(), prefixLength, matchAll));
    }
}
