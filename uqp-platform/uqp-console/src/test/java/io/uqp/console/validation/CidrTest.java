package io.uqp.console.validation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CidrTest
{
    @ParameterizedTest
    @CsvSource({
            "10.1.2.3/8,           10.0.0.0/8",
            "192.168.1.10,         192.168.1.10/32",
            "0.0.0.0/0,            0.0.0.0/0",
            "' 10.20.0.0/16 ',     10.20.0.0/16",
            "172.16.5.4/12,        172.16.0.0/12",
            "255.255.255.255/31,   255.255.255.254/31",
            "2001:DB8::1/32,       2001:db8::/32",
            "::1,                  ::1/128",
            "::/0,                 ::/0",
            "fe80::1:2/64,         fe80::/64",
            "2001:db8:0:0:1:0:0:1, 2001:db8::1:0:0:1/128",
            "1:0:0:2:0:0:0:3,      1:0:0:2::3/128",
            "1:2:3:4:5:6:7:8/128,  1:2:3:4:5:6:7:8/128",
            "2001:db8:0:1::/64,    2001:db8:0:1::/64",
            "fd00::1.2.3.4,        fd00::102:304/128",
            "1:2:3:4:5:6:7::,      1:2:3:4:5:6:7:0/128",
            "2001:0db8::1,         2001:db8::1/128",
            "10.0.0.0/08,          10.0.0.0/8",
            "10.0.0.1/32,          10.0.0.1/32",
            "1.2.3.4/0,            0.0.0.0/0",
    })
    void validRangesAreNormalised(String input, String expected)
    {
        assertEquals(Optional.of(expected), Cidr.normalize(input));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", " ", "abc", "example.com/8", "10.0.0.0/33", "256.1.1.1/8", "10.0.0/8", "10.0.0.0/", "10.0.0.0/-1",
            "010.0.0.0/8", "10.0.0.0/8/9", "1.2.3.4 /8", "1.2.3.4.5", "1..2.3", "１.2.3.4",
            "1::2::3", "12345::/16", ":1::2", "1:2:3:4:5:6:7:8:9", "::/129", "::ffff:10.0.0.1", "::ffff:10.0.0.0/104",
            "1.2.3.4::", "g::1", "[::1]",
            // lenient forms the parser settings (the same as the gateway's) refuse
            "fe80::1%eth0", "10.0.0.0/255.0.0.0", "*", "1.2.3.*", "1-2.3.4.5", "/8", "0x0a.0.0.1", "10.1", "167772161",
            "00000::1", "::ffff:0:0/95"
    })
    void invalidRangesAreRejected(String input)
    {
        assertEquals(Optional.empty(), Cidr.normalize(input), "input: " + input);
    }

    @Test
    void nullIsRejected()
    {
        assertEquals(Optional.empty(), Cidr.normalize(null));
    }
}
