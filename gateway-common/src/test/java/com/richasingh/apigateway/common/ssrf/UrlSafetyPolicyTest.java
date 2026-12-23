package com.richasingh.apigateway.common.ssrf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.common.ssrf.UnsafeUrlException.Reason;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class UrlSafetyPolicyTest {

    /** Fake DNS: a public name, private names, and names that resolve (partly) to blocked addresses. */
    private static final Map<String, List<String>> DNS = Map.of(
            "public.example", List.of("93.184.216.34"),
            "v6only.example", List.of("2001:db8::10"),
            "allowed.example", List.of("10.20.0.5"),
            "private.example", List.of("10.1.2.3"),
            "rebind.example", List.of("93.184.216.34", "127.0.0.1"),
            "nat64.example", List.of("64:ff9b::7f00:1"),
            "meta.example", List.of("169.254.169.254"));

    private final List<String> lookups = new ArrayList<>();

    private final HostResolver fakeResolver = host -> {
        lookups.add(host);
        List<String> answers = DNS.get(host);
        if (answers == null) {
            throw new UnknownHostException(host);
        }
        List<InetAddress> addresses = new ArrayList<>();
        for (String answer : answers) {
            addresses.add(InetAddress.getByName(answer));
        }
        return addresses;
    };

    private UrlSafetyPolicy policy(boolean allowHttp, String... allowedCidrs) {
        List<CidrBlock> cidrs = new ArrayList<>();
        for (String cidr : allowedCidrs) {
            cidrs.add(CidrBlock.parse(cidr));
        }
        return new UrlSafetyPolicy(new SsrfSettings(allowHttp, Set.of(80, 443, 8080, 8443), cidrs), fakeResolver);
    }

    private final UrlSafetyPolicy policy = policy(true, "10.20.0.0/16");

    @ParameterizedTest
    @ValueSource(strings = {
            "https://public.example",
            "https://public.example/",
            "http://public.example:8080",
            "https://PUBLIC.Example.",
            "https://93.184.216.34:8443",
            "https://[2001:db8::1]",
            "https://v6only.example",
            "https://allowed.example",
            "http://10.20.0.5:8080"})
    void safeUrlsAreAccepted(String url) {
        assertThat(policy.check(url).addresses()).isNotEmpty();
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
            "' https://public.example',                INVALID_SYNTAX",
            "public.example,                            INVALID_SYNTAX",
            "file:///etc/passwd,                        INVALID_SYNTAX",
            "javascript:alert(1),                       INVALID_SYNTAX",
            "https://public.example\\@evil.example,     INVALID_SYNTAX",
            "ftp://public.example,                      SCHEME_NOT_ALLOWED",
            "gopher://public.example,                   SCHEME_NOT_ALLOWED",
            "https://user:pass@public.example,          USERINFO_NOT_ALLOWED",
            "https://user@public.example,               USERINFO_NOT_ALLOWED",
            "https://public.example?x=1,                QUERY_OR_FRAGMENT_NOT_ALLOWED",
            "https://public.example#top,                QUERY_OR_FRAGMENT_NOT_ALLOWED",
            "https://public.example/orders,             PATH_NOT_ALLOWED",
            "https://public.example:22,                 PORT_NOT_ALLOWED",
            "https://public.example:6379,               PORT_NOT_ALLOWED",
            "http://2130706433,                         INVALID_HOST",
            "http://0177.0.0.1,                         INVALID_HOST",
            "http://0x7f.0.0.1,                         INVALID_HOST",
            "http://0x7f000001,                         INVALID_HOST",
            "http://127.1,                              INVALID_HOST",
            "http://bad_host.example,                   INVALID_HOST",
            "http://127.0.0.1,                          BLOCKED_ADDRESS",
            "http://127.0.0.1:8080,                     BLOCKED_ADDRESS",
            "http://0.0.0.0,                            BLOCKED_ADDRESS",
            "http://[::1],                              BLOCKED_ADDRESS",
            "http://[::],                               BLOCKED_ADDRESS",
            "http://[::ffff:127.0.0.1],                 BLOCKED_ADDRESS",
            "http://[::ffff:7f00:1],                    BLOCKED_ADDRESS",
            "http://[::127.0.0.1],                      BLOCKED_ADDRESS",
            "http://[64:ff9b::7f00:1],                  BLOCKED_ADDRESS",
            "http://[2002:7f00:1::],                    BLOCKED_ADDRESS",
            "http://[fe80::1],                          BLOCKED_ADDRESS",
            "http://169.254.169.254,                    BLOCKED_ADDRESS",
            "http://[fd00:ec2::254],                    BLOCKED_ADDRESS",
            "http://100.100.100.200,                    BLOCKED_ADDRESS",
            "http://224.0.0.1,                          BLOCKED_ADDRESS",
            "http://255.255.255.255,                    BLOCKED_ADDRESS",
            "http://240.0.0.1,                          BLOCKED_ADDRESS",
            "http://[ff02::1],                          BLOCKED_ADDRESS",
            "http://localhost:8080,                     BLOCKED_HOST_NAME",
            "http://api.localhost,                      BLOCKED_HOST_NAME",
            "http://metadata.google.internal,           BLOCKED_HOST_NAME",
            "http://10.0.0.1,                           PRIVATE_ADDRESS_NOT_ALLOWED",
            "http://172.16.5.4,                         PRIVATE_ADDRESS_NOT_ALLOWED",
            "http://192.168.1.1,                        PRIVATE_ADDRESS_NOT_ALLOWED",
            "http://100.64.0.1,                         PRIVATE_ADDRESS_NOT_ALLOWED",
            "http://198.18.0.1,                         PRIVATE_ADDRESS_NOT_ALLOWED",
            "http://[fd12::1],                          PRIVATE_ADDRESS_NOT_ALLOWED",
            "http://[::ffff:10.0.0.1],                  PRIVATE_ADDRESS_NOT_ALLOWED",
            "http://private.example,                    PRIVATE_ADDRESS_NOT_ALLOWED",
            "http://rebind.example,                     BLOCKED_ADDRESS",
            "http://nat64.example,                      BLOCKED_ADDRESS",
            "http://meta.example,                       BLOCKED_ADDRESS",
            "http://unknown.example,                    UNRESOLVABLE_HOST"})
    void unsafeUrlsAreRefusedWithTheirReason(String url, Reason reason) {
        assertThatThrownBy(() -> policy.check(url))
                .isInstanceOfSatisfying(UnsafeUrlException.class, ex -> assertThat(ex.getReason()).isEqualTo(reason));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void blankUrlsAreInvalid(String url) {
        assertThatThrownBy(() -> policy.check(url))
                .isInstanceOfSatisfying(UnsafeUrlException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(Reason.INVALID_SYNTAX));
    }

    @Test
    void plainHttpIsRefusedUnlessAllowed() {
        assertThatThrownBy(() -> policy(false).check("http://public.example"))
                .isInstanceOfSatisfying(UnsafeUrlException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(Reason.SCHEME_NOT_ALLOWED));
        assertThat(policy(false).check("https://public.example").port()).isEqualTo(443);
    }

    @Test
    void absoluteBlocklistWinsOverTheAllowlist() {
        UrlSafetyPolicy permissive = policy(true, "127.0.0.0/8", "169.254.0.0/16", "10.0.0.0/8");

        assertThatThrownBy(() -> permissive.check("http://127.0.0.1"))
                .isInstanceOfSatisfying(UnsafeUrlException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(Reason.BLOCKED_ADDRESS));
        assertThatThrownBy(() -> permissive.check("http://169.254.169.254"))
                .isInstanceOf(UnsafeUrlException.class);
        assertThat(permissive.check("http://10.9.9.9").host()).isEqualTo("10.9.9.9");
    }

    @Test
    void hostIsNormalisedAndDefaultPortsApplied() {
        UrlSafetyPolicy.SafeUrl url = policy.check("http://PUBLIC.example.");

        assertThat(url.host()).isEqualTo("public.example");
        assertThat(url.port()).isEqualTo(80);
        assertThat(lookups).containsExactly("public.example");
    }

    @Test
    void ipLiteralsAreNeverLookedUpInDns() {
        policy.check("https://93.184.216.34");
        policy.check("https://[2001:db8::1]");

        assertThat(lookups).isEmpty();
    }

    @Test
    void errorMessagesNeverContainTheUrl() {
        String url = "http://user:secret-password@public.example";

        assertThatThrownBy(() -> policy.check(url))
                .hasMessage(Reason.USERINFO_NOT_ALLOWED.message())
                .message().doesNotContain("secret-password");
    }

    // ----- Syntax-only check (route loading) -----

    @Test
    void syntaxCheckNeverResolvesNames() {
        UrlSafetyPolicy.TargetSyntax target = policy.checkSyntax("http://Unknown.Example:8080/");

        assertThat(target.host()).isEqualTo("unknown.example");
        assertThat(target.port()).isEqualTo(8080);
        assertThat(lookups).isEmpty();
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
            "ftp://public.example,               SCHEME_NOT_ALLOWED",
            "https://public.example/orders,      PATH_NOT_ALLOWED",
            "https://public.example:22,          PORT_NOT_ALLOWED",
            "http://127.0.0.1:8080,              BLOCKED_ADDRESS",
            "http://169.254.169.254,             BLOCKED_ADDRESS",
            "http://[::ffff:127.0.0.1],          BLOCKED_ADDRESS",
            "http://10.0.0.1,                    PRIVATE_ADDRESS_NOT_ALLOWED",
            "http://localhost,                   BLOCKED_HOST_NAME",
            "http://metadata.google.internal,    BLOCKED_HOST_NAME",
            "http://0x7f.0.0.1,                  INVALID_HOST"})
    void syntaxCheckRefusesEverythingDecidableWithoutDns(String url, Reason reason) {
        assertThatThrownBy(() -> policy.checkSyntax(url))
                .isInstanceOfSatisfying(UnsafeUrlException.class, ex -> assertThat(ex.getReason()).isEqualTo(reason));
        assertThat(lookups).isEmpty();
    }

    // ----- Connection-time checks (host name before resolution, then each resolved address) -----

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
            "localhost,                   BLOCKED_HOST_NAME",
            "LOCALHOST.,                  BLOCKED_HOST_NAME",
            "db.localhost,                BLOCKED_HOST_NAME",
            "metadata.google.internal,    BLOCKED_HOST_NAME",
            "bad_host.example,            INVALID_HOST",
            "127.0.0.1,                   BLOCKED_ADDRESS",
            "::1,                         BLOCKED_ADDRESS",
            "[::1],                       BLOCKED_ADDRESS",
            "0:0:0:0:0:0:0:1,             BLOCKED_ADDRESS",
            "169.254.169.254,             BLOCKED_ADDRESS",
            "10.0.0.1,                    PRIVATE_ADDRESS_NOT_ALLOWED"})
    void hostNameCheckRefusesBlockedNamesAndLiterals(String host, Reason reason) {
        assertThatThrownBy(() -> policy.checkHostName(host))
                .isInstanceOfSatisfying(UnsafeUrlException.class, ex -> assertThat(ex.getReason()).isEqualTo(reason));
    }

    @Test
    void hostNameCheckAcceptsOrdinaryNamesAndAllowedLiterals() {
        policy.checkHostName("orders.internal");
        policy.checkHostName("public.example.");
        policy.checkHostName("10.20.0.5");
        policy.checkHostName("2001:db8::1");

        assertThat(lookups).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "127.9.9.9", "0.0.0.0", "169.254.169.254", "100.100.100.200", "::1",
            "fe80::1", "fd00:ec2::254", "::ffff:127.0.0.1", "64:ff9b::a9fe:a9fe", "2002:a9fe:a9fe::", "224.0.0.1"})
    void addressCheckRefusesTheAbsoluteBlocklist(String address) throws UnknownHostException {
        InetAddress resolved = InetAddress.getByName(address);

        assertThatThrownBy(() -> policy.checkAddress(resolved))
                .isInstanceOfSatisfying(UnsafeUrlException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(Reason.BLOCKED_ADDRESS));
    }

    @Test
    void addressCheckAppliesTheAllowlistToPrivateRanges() throws UnknownHostException {
        policy.checkAddress(InetAddress.getByName("10.20.3.4"));
        policy.checkAddress(InetAddress.getByName("93.184.216.34"));

        assertThatThrownBy(() -> policy.checkAddress(InetAddress.getByName("192.168.0.10")))
                .isInstanceOfSatisfying(UnsafeUrlException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(Reason.PRIVATE_ADDRESS_NOT_ALLOWED));
    }

    // ----- Development-only loopback opt-in -----

    private UrlSafetyPolicy loopbackPolicy() {
        return new UrlSafetyPolicy(new SsrfSettings(true, Set.of(80, 8080), List.of(), true), fakeResolver);
    }

    @Test
    void loopbackIsBlockedByDefault() {
        assertThat(new SsrfSettings(true, Set.of(80), List.of()).allowLoopback()).isFalse();
    }

    @Test
    void loopbackOptInOpensOnlyLoopback() throws UnknownHostException {
        UrlSafetyPolicy dev = loopbackPolicy();

        assertThat(dev.check("http://127.0.0.1:8080").port()).isEqualTo(8080);
        assertThat(dev.checkSyntax("http://localhost:8080").host()).isEqualTo("localhost");
        dev.checkHostName("api.localhost");
        dev.checkAddress(InetAddress.getByName("::1"));
        dev.checkAddress(InetAddress.getByName("::ffff:127.0.0.1"));

        for (String stillBlocked : List.of("0.0.0.0", "169.254.169.254", "100.100.100.200", "fe80::1", "::")) {
            InetAddress address = InetAddress.getByName(stillBlocked);
            assertThatThrownBy(() -> dev.checkAddress(address)).isInstanceOf(UnsafeUrlException.class);
        }
        assertThatThrownBy(() -> dev.checkHostName("metadata.google.internal"))
                .isInstanceOfSatisfying(UnsafeUrlException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(Reason.BLOCKED_HOST_NAME));
        assertThatThrownBy(() -> dev.check("http://10.0.0.1"))
                .isInstanceOfSatisfying(UnsafeUrlException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(Reason.PRIVATE_ADDRESS_NOT_ALLOWED));
    }
}