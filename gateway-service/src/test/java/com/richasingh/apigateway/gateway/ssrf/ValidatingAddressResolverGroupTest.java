package com.richasingh.apigateway.gateway.ssrf;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.common.ssrf.CidrBlock;
import com.richasingh.apigateway.common.ssrf.SsrfSettings;
import com.richasingh.apigateway.common.ssrf.UnsafeUrlException.Reason;
import com.richasingh.apigateway.common.ssrf.UrlSafetyPolicy;
import io.netty.resolver.AddressResolver;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ImmediateEventExecutor;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Connection-time validation of resolved backend addresses, with a scripted DNS. The addresses handed to the
 * connector must be exactly the validated ones.
 */
class ValidatingAddressResolverGroupTest {

    private static final UrlSafetyPolicy POLICY = new UrlSafetyPolicy(
            new SsrfSettings(true, Set.of(80, 8080), List.of(CidrBlock.parse("10.20.0.0/16"))),
            host -> {
                throw new AssertionError("The connection-time check must never use the blocking resolver");
            });

    private final FakeDnsResolverGroup dns = new FakeDnsResolverGroup();
    private final AddressResolver<InetSocketAddress> resolver =
            new ValidatingAddressResolverGroup(dns, POLICY).getResolver(ImmediateEventExecutor.INSTANCE);

    private Future<List<InetSocketAddress>> resolveAll(String host) {
        return resolver.resolveAll(InetSocketAddress.createUnresolved(host, 8080));
    }

    private static void assertBlocked(Future<?> result, Reason reason) {
        assertThat(result.isDone()).isTrue();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.cause()).isInstanceOfSatisfying(BlockedDestinationException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(reason));
        // Nothing about the destination leaks through the message.
        assertThat(result.cause().getMessage()).doesNotContain("169.254").doesNotContain(".test");
    }

    @Test
    void publicAndAllowlistedAnswersAreReturnedUnchanged() {
        dns.answer("orders.test", List.of("93.184.216.34", "10.20.0.7"));

        Future<List<InetSocketAddress>> result = resolveAll("orders.test");

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getNow()).extracting(address -> address.getAddress().getHostAddress())
                .containsExactly("93.184.216.34", "10.20.0.7");
        assertThat(result.getNow()).allSatisfy(address -> assertThat(address.getPort()).isEqualTo(8080));
    }

    @Test
    void aNameResolvingToTheMetadataAddressIsRefused() {
        dns.answer("meta.test", List.of("169.254.169.254"));

        assertBlocked(resolveAll("meta.test"), Reason.BLOCKED_ADDRESS);
    }

    @Test
    void oneBlockedAddressInAMultiAddressAnswerRefusesTheWholeAnswer() {
        dns.answer("mixed.test", List.of("93.184.216.34", "10.0.0.1"));

        assertBlocked(resolveAll("mixed.test"), Reason.PRIVATE_ADDRESS_NOT_ALLOWED);
    }

    @Test
    void dnsRebindingIsCaughtOnTheNextResolution() {
        dns.answer("rebind.test", List.of("93.184.216.34"), List.of("127.0.0.1"));

        assertThat(resolveAll("rebind.test").isSuccess()).isTrue();
        assertBlocked(resolveAll("rebind.test"), Reason.BLOCKED_ADDRESS);
        assertThat(dns.lookups("rebind.test")).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"64:ff9b::a9fe:a9fe", "::ffff:169.254.169.254", "2002:7f00:1::", "fe80::1"})
    void ipv6AnswersEmbeddingBlockedAddressesAreRefused(String answer) {
        dns.answer("v6.test", List.of(answer));

        assertBlocked(resolveAll("v6.test"), Reason.BLOCKED_ADDRESS);
    }

    @Test
    void blockedHostNamesAreRefusedBeforeAnyLookup() {
        assertBlocked(resolveAll("localhost"), Reason.BLOCKED_HOST_NAME);
        assertBlocked(resolveAll("metadata.google.internal"), Reason.BLOCKED_HOST_NAME);
        assertThat(dns.lookups("localhost")).isZero();
    }

    @Test
    void ipLiteralsAreValidatedToo() {
        assertBlocked(resolveAll("127.0.0.1"), Reason.BLOCKED_ADDRESS);
        assertBlocked(resolveAll("169.254.169.254"), Reason.BLOCKED_ADDRESS);
        assertThat(resolveAll("93.184.216.34").isSuccess()).isTrue();
    }

    @Test
    void alreadyResolvedAddressesAreNeverTrustedAsResolved() throws UnknownHostException {
        InetSocketAddress resolved = new InetSocketAddress(InetAddress.getByName("169.254.169.254"), 80);

        assertThat(resolver.isResolved(resolved)).isFalse();
        assertBlocked(resolver.resolveAll(resolved), Reason.BLOCKED_ADDRESS);
        assertBlocked(resolver.resolve(resolved), Reason.BLOCKED_ADDRESS);
    }

    @Test
    void singleResolutionReturnsTheFirstValidatedAddress() {
        dns.answer("orders.test", List.of("93.184.216.34", "93.184.216.35"));

        Future<InetSocketAddress> result = resolver.resolve(InetSocketAddress.createUnresolved("orders.test", 80));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getNow().getAddress().getHostAddress()).isEqualTo("93.184.216.34");
    }

    @Test
    void dnsFailuresPropagateAsResolutionErrorsNotAsSsrfRefusals() {
        Future<List<InetSocketAddress>> result = resolveAll("unknown.test");

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.cause()).isInstanceOf(UnknownHostException.class);
    }

    @Test
    void loopbackIsAllowedOnlyWithTheDevelopmentOptIn() {
        UrlSafetyPolicy dev = new UrlSafetyPolicy(new SsrfSettings(true, Set.of(80), List.of(), true), host -> {
            throw new AssertionError();
        });
        AddressResolver<InetSocketAddress> devResolver =
                new ValidatingAddressResolverGroup(dns, dev).getResolver(ImmediateEventExecutor.INSTANCE);
        dns.answer("dev.test", List.of("127.0.0.1"), List.of("169.254.169.254"));

        assertThat(devResolver.resolveAll(InetSocketAddress.createUnresolved("dev.test", 80)).isSuccess()).isTrue();
        assertBlocked(devResolver.resolveAll(InetSocketAddress.createUnresolved("dev.test", 80)),
                Reason.BLOCKED_ADDRESS);
    }
}
