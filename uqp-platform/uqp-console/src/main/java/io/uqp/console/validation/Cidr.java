package io.uqp.console.validation;

import inet.ipaddr.AddressStringParameters.RangeParameters;
import inet.ipaddr.IPAddress;
import inet.ipaddr.IPAddressString;
import inet.ipaddr.IPAddressStringParameters;

import java.util.Optional;

/**
 * Validates and normalises IPv4 / IPv6 network ranges written as CIDR with the IPAddress library, parsed with the same
 * settings as the gateway's matcher, so every range stored here is one the gateway can match. Only literals are parsed
 * (never DNS). A bare address means that single host ({@code /32} or {@code /128}). Host bits are cleared
 * ({@code 10.1.2.3/8} becomes {@code 10.0.0.0/8}) and IPv6 is written in the RFC 5952 short form, so the same range is
 * always stored the same way.
 */
public final class Cidr
{
    private static final IPAddressStringParameters PARSE_OPTIONS = parseOptions();

    private Cidr() {}

    /**
     * Plain IPv4/IPv6 literals with an optional prefix length. Refused: leading zeros in IPv4 ({@code 010}), inet_aton
     * forms ({@code 10.1.2}, hex, octal, a single number), masks, ranges, wildcards, {@code *}, zones, binary and base 85.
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

    public static Optional<String> normalize(String input)
    {
        if (input == null) {
            return Optional.empty();
        }
        String s = input.trim();
        if (s.isEmpty() || s.length() > 64) {
            return Optional.empty();
        }
        IPAddress address = new IPAddressString(s, PARSE_OPTIONS).getAddress();
        // The gateway reads ::ffff:a.b.c.d as IPv4 and could never match it; ask for plain IPv4.
        if (address == null || (address.isIPv6() && address.toIPv6().isIPv4Mapped())) {
            return Optional.empty();
        }
        int prefix = address.isPrefixed() ? address.getNetworkPrefixLength() : address.getBitCount();
        return Optional.of(address.toPrefixBlock(prefix).toCanonicalString());
    }
}
