package com.richasingh.apigateway.common.ssrf;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class IpAddressLiteralTest {

    @ParameterizedTest
    @ValueSource(strings = {"203.0.113.7", "10.0.0.1", "0.0.0.0", "2001:db8::7", "::1", "::ffff:198.51.100.1"})
    void acceptsExactLiterals(String text) throws Exception {
        assertThat(IpAddressLiteral.parse(text)).contains(InetAddress.getByName(text));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"localhost", "gateway-1", "example.com", "127.1", "0177.0.0.1", "2130706433",
            "203.0.113.7:8080", "[2001:db8::7]", "[2001:db8::7]:443", "fe80::1%eth0", " 203.0.113.7", "unknown",
            "1.2.3.4.5", "256.1.1.1"})
    void rejectsEverythingElseWithoutALookup(String text) {
        assertThat(IpAddressLiteral.parse(text)).isEmpty();
    }
}
