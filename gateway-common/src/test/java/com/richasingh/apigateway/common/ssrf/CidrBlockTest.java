package com.richasingh.apigateway.common.ssrf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.net.InetAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class CidrBlockTest {

    @ParameterizedTest(name = "{1} in {0} = {2}")
    @CsvSource({
            "10.0.0.0/8,      10.255.1.2,      true",
            "10.0.0.0/8,      11.0.0.1,        false",
            "172.16.0.0/12,   172.31.255.255,  true",
            "172.16.0.0/12,   172.32.0.0,      false",
            "192.168.1.0/24,  192.168.1.200,   true",
            "0.0.0.0/0,       8.8.8.8,         true",
            "203.0.113.7/32,  203.0.113.7,     true",
            "203.0.113.7/32,  203.0.113.8,     false",
            "fc00::/7,        fd12:3456::1,    true",
            "fc00::/7,        fe80::1,         false",
            "fe80::/10,       febf::1,         true",
            "10.0.0.0/8,      ::ffff:a00:1,    true",
            "fc00::/7,        10.0.0.1,        false"})
    void containment(String cidr, String address, boolean expected) throws Exception {
        assertThat(CidrBlock.parse(cidr).contains(InetAddress.getByName(address))).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.0.0.0", "10.0.0.0/", "/8", "10.0.0.0/33", "10.0.0.1/8", "010.0.0.0/8",
            "example.com/8", "fc00::/129", "fc00::1/7", "10.0.0.0/x", "::ffff:10.0.0.0/104"})
    void invalidBlocksAreRejected(String cidr) {
        assertThatIllegalArgumentException().isThrownBy(() -> CidrBlock.parse(cidr));
    }

    @Test
    void equalityAndTextForm() {
        assertThat(CidrBlock.parse(" 10.1.0.0/16 ")).isEqualTo(CidrBlock.parse("10.1.0.0/16"))
                .hasToString("10.1.0.0/16");
    }
}
