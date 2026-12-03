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

import org.junit.jupiter.api.Test;

import java.util.List;

import static io.trino.gateway.uqp.auth.CidrMatcher.isValidCidr;
import static io.trino.gateway.uqp.auth.CidrMatcher.matches;
import static io.trino.gateway.uqp.auth.CidrMatcher.matchesAny;
import static io.trino.gateway.uqp.auth.CidrMatcher.parseIp;
import static org.assertj.core.api.Assertions.assertThat;

class TestCidrMatcher
{
    @Test
    void matchesIpv4Prefixes()
    {
        assertThat(matchesAny("10.244.3.15", List.of("192.168.0.0/16", "10.244.0.0/16"))).isTrue();
        assertThat(matchesAny("10.245.0.1", List.of("10.244.0.0/16"))).isFalse();
        assertThat(matches("10.1.2.3", "10.1.2.3")).isTrue();
        assertThat(matches("10.1.2.4", "10.1.2.3")).isFalse();
        assertThat(matches("10.1.2.3", "10.1.2.2/31")).isTrue();
        assertThat(matches("10.1.2.4", "10.1.2.2/31")).isFalse();
        assertThat(matches("172.31.255.255", "172.16.0.0/12")).isTrue();
        assertThat(matches("172.32.0.0", "172.16.0.0/12")).isFalse();
        assertThat(matches("8.8.8.8", "0.0.0.0/0")).isTrue();
        assertThat(matchesAny("8.8.8.8", List.of())).isFalse();
        assertThat(matchesAny("8.8.8.8", null)).isFalse();
    }

    @Test
    void malformedCidrsMatchNothing()
    {
        // "/-1" used to match every address and "/33" acted as /32
        for (String cidr : List.of("10.0.0.0/-1", "10.0.0.0/33", "10.0.0.0/40", "10.0.0.0/", "10.0.0.0/8/8", "10.0.0/8", "relay.example.com/8", "", " ", "10.0.0.0/abc")) {
            assertThat(isValidCidr(cidr)).as(cidr).isFalse();
            assertThat(matches("10.1.2.3", cidr)).as(cidr).isFalse();
        }
        assertThat(isValidCidr("10.0.0.0/8")).isTrue();
        assertThat(isValidCidr("127.0.0.1")).isTrue();
        assertThat(isValidCidr("2001:db8::/32")).isTrue();
        assertThat(isValidCidr("2001:db8::/129")).isFalse();
    }

    @Test
    void parsesOnlyIpLiterals()
    {
        // Host names are refused instead of resolved, so no DNS lookup runs on a request thread
        assertThat(parseIp("localhost")).isEmpty();
        assertThat(parseIp("uqp-gateway.uqp.svc.cluster.local")).isEmpty();
        assertThat(parseIp("10.1.2")).isEmpty();
        assertThat(parseIp("")).isEmpty();
        assertThat(parseIp(null)).isEmpty();
        assertThat(parseIp(" 10.1.2.3 ")).isPresent();
        assertThat(matchesAny("localhost", List.of("0.0.0.0/0"))).isFalse();
    }

    @Test
    void matchesIpv6()
    {
        assertThat(matches("2001:db8::1", "2001:db8::/32")).isTrue();
        assertThat(matches("2001:db9::1", "2001:db8::/32")).isFalse();
        assertThat(matches("2001:db8::1", "10.0.0.0/8")).isFalse();
        assertThat(matches("::1", "127.0.0.1/32")).isTrue();
        assertThat(matches("::ffff:10.1.2.3", "10.0.0.0/8")).isTrue();
        assertThat(matches("2001:db8::1", "0.0.0.0/0")).isTrue();
    }

    @Test
    void acceptsTheBracketedIpv6FormJettyReports()
    {
        // Jetty 12's getRemoteAddr() wraps an IPv6 peer in brackets; it must still match, including 0.0.0.0/0
        assertThat(parseIp("[2001:db8::1]")).isPresent();
        assertThat(matches("[2001:db8::1]", "2001:db8::/32")).isTrue();
        assertThat(matchesAny("[2001:db8::1]", List.of("0.0.0.0/0"))).isTrue();
        assertThat(matches("[::1]", "127.0.0.1/32")).isTrue();
        assertThat(parseIp("[2001:db8::1")).isEmpty();
        assertThat(parseIp("[]")).isEmpty();
        assertThat(parseIp("[localhost]")).isEmpty();
    }

    @Test
    void refusesTheLenientFormsTheConsoleRefuses()
    {
        // Same parser settings as the console: no IPv4 leading zeros, inet_aton forms, masks, ranges, wildcards or zones
        for (String ip : List.of(
                "010.1.2.3",
                "10.1.2.03",
                "0x0a.1.2.3",
                "167772160",
                "10.1.2",
                "10.*.2.3",
                "10.0-1.2.3",
                "*",
                "fd00::1.2.3.*",
                "fe80::1%eth0",
                "2001:00db8::1",
                "::ffff:010.1.2.3",
                "１.2.3.4",
                "10.1.2.3/32")) {
            assertThat(parseIp(ip)).as(ip).isEmpty();
        }
        for (String cidr : List.of(
                "010.0.0.0/8",
                "10.0.0.0/255.0.0.0",
                "10.*.0.0/16",
                "*",
                "/8",
                "[::1]",
                "1.2.3.4 /8",
                "fe80::%eth0/64",
                "fd00::01.2.3.4",
                "::ffff:10.0.0.1",
                "::ffff:10.0.0.0/104")) {
            assertThat(isValidCidr(cidr)).as(cidr).isFalse();
            assertThat(matches("10.0.0.1", cidr)).as(cidr).isFalse();
        }
    }

    @Test
    void matchesWhatTheConsoleAccepts()
    {
        // Host bits are ignored, as the console clears them (10.1.2.3/8 is stored as 10.0.0.0/8)
        assertThat(matches("10.200.1.1", "10.1.2.3/8")).isTrue();
        assertThat(matches("11.0.0.1", "10.1.2.3/8")).isFalse();
        assertThat(matches("2001:db8::abcd", "2001:DB8::1/32")).isTrue();
        assertThat(matches("2001:db8::1", "2001:0db8::/32")).isTrue();
        assertThat(matches("fd00::102:304", "fd00::1.2.3.4")).isTrue();
        assertThat(matches("fe80::9", "fe80::/64")).isTrue();
        // ::/0 also admits IPv4, like 0.0.0.0/0 admits IPv6
        assertThat(matches("10.1.2.3", "::/0")).isTrue();
        assertThat(matches("[::1]", "::/0")).isTrue();
    }
}
