package com.richasingh.apigateway.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ClientAddressesTest {

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
            "10.0.0.1, v4:10.0.0.1",
            "' 10.0.0.1 ', v4:10.0.0.1",
            "010.000.000.001, v4:10.0.0.1",
            "::ffff:10.0.0.1, v4:10.0.0.1",
            "127.0.0.1, v4:127.0.0.1",
            "2001:db8::1, v6:2001:db8:0:0:0:0:0:0/64",
            "2001:DB8:0:0:abcd:1:2:3, v6:2001:db8:0:0:0:0:0:0/64",
            "[2001:db8::1], v6:2001:db8:0:0:0:0:0:0/64",
            "fe80::1%eth0, v6:fe80:0:0:0:0:0:0:0/64",
            "0:0:0:0:0:0:0:1, v6:0:0:0:0:0:0:0:0/64",
            "2001:db8:1:2::1, v6:2001:db8:1:2:0:0:0:0/64"
    })
    void equivalentSpellingsShareOneBucket(String remoteAddress, String expected) {
        assertThat(ClientAddresses.bucket(remoteAddress)).isEqualTo(expected);
    }

    @Test
    void addressesInDifferentSlash64sGetDifferentBuckets() {
        assertThat(ClientAddresses.bucket("2001:db8:0:1::1")).isNotEqualTo(ClientAddresses.bucket("2001:db8:0:2::1"));
        assertThat(ClientAddresses.bucket("10.0.0.1")).isNotEqualTo(ClientAddresses.bucket("10.0.0.2"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "localhost", "example.com", "256.1.1.1", "1.2.3", "1.2.3.4.5", "10.0.0.1, 10.0.0.2",
            "apigw:adminlogin:x", "*", "\r\nINJECT", "::zz", "1:2:3:4:5:6:7:8:9"})
    void anythingThatIsNotAnIpLiteralGetsTheInvalidBucket(String remoteAddress) {
        assertThat(ClientAddresses.bucket(remoteAddress)).isEqualTo(ClientAddresses.INVALID);
    }

    @Test
    void nullIsInvalid() {
        assertThat(ClientAddresses.bucket(null)).isEqualTo(ClientAddresses.INVALID);
    }

    @Test
    void bucketsOnlyContainSafeCharacters() {
        for (String input : new String[] {"10.0.0.1", "2001:db8::1", "::ffff:1.2.3.4", "garbage\u0000"}) {
            assertThat(ClientAddresses.bucket(input)).matches("[0-9a-fv.:/]+|invalid");
        }
    }

    @Test
    void usernameKeysCanNeverAddressAnIpCounter() {
        // A username that looks like an IP key still lands under the username prefix.
        String crafted = LoginAttemptService.key("-ip:v4:10.0.0.1");
        assertThat(crafted).isEqualTo("apigw:adminlogin:-ip:v4:10.0.0.1");
        assertThat(crafted).isNotEqualTo(LoginRateLimiter.key("10.0.0.1"));
        assertThat(LoginRateLimiter.key("10.0.0.1")).isEqualTo("apigw:adminlogin-ip:v4:10.0.0.1");
        assertThat(LoginRateLimiter.KEY_PREFIX).doesNotStartWith(LoginAttemptService.KEY_PREFIX);
    }
}
