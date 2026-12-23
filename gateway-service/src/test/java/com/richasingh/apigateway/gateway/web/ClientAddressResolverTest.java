package com.richasingh.apigateway.gateway.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;

/** Which address is the client's: the TCP peer, unless the peer is an explicitly configured trusted proxy. */
class ClientAddressResolverTest {

    private static final String NGINX = "172.30.10.5";
    private static final String CLIENT = "203.0.113.7";

    private static ClientAddressResolver trusting(String... cidrs) {
        return new ClientAddressResolver(new ClientAddressProperties(Arrays.asList(cidrs)));
    }

    private static MockServerHttpRequest.BaseBuilder<?> from(String peer) throws Exception {
        return MockServerHttpRequest.get("/api/x").remoteAddress(new InetSocketAddress(InetAddress.getByName(peer), 4711));
    }

    @Test
    void withoutTrustedProxiesForwardingHeadersAreAlwaysIgnored() throws Exception {
        ClientAddressResolver resolver = ClientAddressResolver.peerOnly();

        assertThat(resolver.clientAddress(from(NGINX).header("X-Forwarded-For", CLIENT)
                .header("Forwarded", "for=" + CLIENT).build())).isEqualTo(NGINX);
    }

    @Test
    void aTrustedProxysSingleEntryIsTheClient() throws Exception {
        assertThat(trusting("172.30.10.0/24").clientAddress(from(NGINX).header("X-Forwarded-For", CLIENT).build()))
                .isEqualTo(CLIENT);
    }

    @Test
    void anUntrustedPeerCannotChooseItsAddress() throws Exception {
        ClientAddressResolver resolver = trusting("172.30.10.0/24");

        assertThat(resolver.clientAddress(from("198.51.100.9").header("X-Forwarded-For", CLIENT).build()))
                .isEqualTo("198.51.100.9");
        // A peer just outside the trusted block is not trusted either.
        assertThat(resolver.clientAddress(from("172.30.11.1").header("X-Forwarded-For", CLIENT).build()))
                .isEqualTo("172.30.11.1");
    }

    @Test
    void entriesWrittenByTheClientNeverWinOverOneAddedByATrustedProxy() throws Exception {
        // A proxy that appends: the client sent "X-Forwarded-For: 1.1.1.1", the proxy added the real address.
        assertThat(trusting("172.30.10.0/24").clientAddress(from(NGINX)
                .header("X-Forwarded-For", "1.1.1.1, " + CLIENT).build())).isEqualTo(CLIENT);
        // The same over several header lines (combined in order).
        assertThat(trusting("172.30.10.0/24").clientAddress(from(NGINX)
                .header("X-Forwarded-For", "1.1.1.1").header("X-Forwarded-For", CLIENT).build())).isEqualTo(CLIENT);
    }

    @Test
    void chainsOfTrustedProxiesAreWalkedFromTheRight() throws Exception {
        assertThat(trusting("172.30.10.0/24", "10.0.0.0/8").clientAddress(from(NGINX)
                .header("X-Forwarded-For", "1.1.1.1, " + CLIENT + ", 10.1.2.3").build())).isEqualTo(CLIENT);
        // Only trusted proxies in the header: the farthest of them is the closest address that can be vouched for.
        assertThat(trusting("172.30.10.0/24", "10.0.0.0/8").clientAddress(from(NGINX)
                .header("X-Forwarded-For", "10.9.9.9, 10.1.2.3").build())).isEqualTo("10.9.9.9");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "unknown", "client.example", "203.0.113.7:5000", "[2001:db8::1]", "127.1",
            "_hidden", "203.0.113.7 203.0.113.8"})
    void anEntryThatIsNotAnExactIpLiteralStopsAtTheLastTrustedHop(String entry) throws Exception {
        assertThat(trusting("172.30.10.0/24").clientAddress(from(NGINX).header("X-Forwarded-For", entry).build()))
                .isEqualTo(NGINX);
        assertThat(trusting("172.30.10.0/24", "10.0.0.0/8").clientAddress(from(NGINX)
                .header("X-Forwarded-For", entry + ", 10.1.2.3").build())).isEqualTo("10.1.2.3");
    }

    @Test
    void aTrustedPeerWithoutTheHeaderIsItself() throws Exception {
        assertThat(trusting("172.30.10.0/24").clientAddress(from(NGINX).build())).isEqualTo(NGINX);
    }

    @Test
    void ipv6ClientsAndProxiesWork() throws Exception {
        assertThat(trusting("fd00:30::/64").clientAddress(from("fd00:30::5")
                .header("X-Forwarded-For", "2001:db8::7").build())).isEqualTo("2001:db8:0:0:0:0:0:7");
        assertThat(trusting("172.30.10.0/24").clientAddress(from(NGINX)
                .header("X-Forwarded-For", "::ffff:" + CLIENT).build())).isEqualTo(CLIENT);
    }

    @Test
    void atMostALimitedNumberOfEntriesIsExamined() throws Exception {
        String trustedHops = IntStream.range(0, 100).mapToObj(i -> "10.0.0." + (i % 250 + 1))
                .collect(Collectors.joining(", "));
        String header = CLIENT + ", " + trustedHops;

        // The client entry lies beyond the limit, so the farthest examined trusted hop is used instead.
        String resolved = trusting("172.30.10.0/24", "10.0.0.0/8").clientAddress(from(NGINX)
                .header("X-Forwarded-For", header).build());
        assertThat(resolved).isNotEqualTo(CLIENT).startsWith("10.0.0.");
    }

    @Test
    void anUnknownPeerHasNoAddress() {
        assertThat(ClientAddressResolver.peerOnly().clientAddress(MockServerHttpRequest.get("/x").build())).isNull();
        assertThat(ClientAddressResolver.peerOnly().clientAddress(MockServerHttpRequest.get("/x")
                .remoteAddress(InetSocketAddress.createUnresolved("host", 1)).build())).isNull();
    }

    @Test
    void zoneIdsAreRemoved() throws Exception {
        assertThat(ClientAddressResolver.peerOnly().clientAddress(from("fe80::1%1").build()))
                .isEqualTo("fe80:0:0:0:0:0:0:1");
    }

    // ----- Configuration -----

    private static ClientAddressProperties bind(String value) {
        return new Binder(new MapConfigurationPropertySource(java.util.Map.of(
                "gateway.client-address.trusted-proxies", value)))
                .bindOrCreate("gateway.client-address", ClientAddressProperties.class);
    }

    @Test
    void aCommaSeparatedListIsBoundAndBlankEntriesAreIgnored() {
        assertThat(bind("172.30.10.0/24, 10.0.0.0/8,").trustedProxies()).containsExactly("172.30.10.0/24", "10.0.0.0/8");
        assertThat(bind("").trustedProxies()).isEmpty();
        assertThat(new ClientAddressProperties(null).trustedProxies()).isEmpty();
    }

    @Test
    void invalidOrAllCoveringBlocksAreRefused() {
        assertThatThrownBy(() -> new ClientAddressProperties(List.of("nginx")))
                .hasMessageContaining("invalid CIDR block");
        assertThatThrownBy(() -> new ClientAddressProperties(List.of("172.30.10.5/24")))
                .hasMessageContaining("invalid CIDR block");
        assertThatThrownBy(() -> new ClientAddressProperties(List.of("0.0.0.0/0")))
                .hasMessageContaining("must not trust every address");
        assertThatThrownBy(() -> new ClientAddressProperties(List.of("::/0")))
                .hasMessageContaining("must not trust every address");
    }
}
