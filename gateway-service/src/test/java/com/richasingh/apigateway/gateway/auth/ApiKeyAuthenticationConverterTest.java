package com.richasingh.apigateway.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.gateway.web.ClientAddressProperties;
import com.richasingh.apigateway.gateway.web.ClientAddressResolver;
import java.net.InetSocketAddress;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpCookie;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.Authentication;

/** Where the gateway accepts a key from, and which caller address the throttle uses. */
class ApiKeyAuthenticationConverterTest {

    private static final String KEY = "agw_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

    private final ApiKeyAuthenticationConverter converter = new ApiKeyAuthenticationConverter();

    private ApiKeyAuthenticationToken convert(MockServerHttpRequest.BaseBuilder<?> request) {
        Authentication result = converter.convert(MockServerWebExchange.from(
                request.remoteAddress(new InetSocketAddress("198.51.100.4", 50000)))).block();
        return (ApiKeyAuthenticationToken) result;
    }

    @Test
    void withoutTheHeaderThereIsNothingToAuthenticate() {
        assertThat(convert(MockServerHttpRequest.get("/api/x"))).isNull();
    }

    @Test
    void theKeyIsReadFromTheHeaderWhateverItsLetterCase() {
        ApiKeyAuthenticationToken token = convert(MockServerHttpRequest.get("/api/x").header("x-api-key", KEY));

        assertThat(token.apiKey()).isEqualTo(KEY);
        assertThat(token.isAuthenticated()).isFalse();
        assertThat(token.toString()).doesNotContain(KEY);
    }

    @Test
    void aRepeatedHeaderIsTreatedAsMalformed() {
        ApiKeyAuthenticationToken token = convert(MockServerHttpRequest.get("/api/x")
                .header("X-API-Key", KEY).header("X-API-Key", KEY));

        assertThat(token).isNotNull();
        assertThat(token.apiKey()).isNull();
    }

    @Test
    void keysInTheQueryStringOrCookiesAreIgnored() {
        assertThat(convert(MockServerHttpRequest.get("/api/x?api_key=" + KEY + "&X-API-Key=" + KEY)
                .cookie(new HttpCookie("X-API-Key", KEY)))).isNull();
    }

    @Test
    void theThrottleUsesTheSocketAddressNotForwardingHeaders() {
        ApiKeyAuthenticationToken token = convert(MockServerHttpRequest.get("/api/x").header("X-API-Key", KEY)
                .header("X-Forwarded-For", "192.0.2.1").header("Forwarded", "for=192.0.2.2"));

        assertThat(token.clientAddress()).isEqualTo("198.51.100.4");
    }

    @Test
    void behindAConfiguredTrustedProxyTheThrottleUsesTheClientItReported() {
        ApiKeyAuthenticationConverter behindProxy = new ApiKeyAuthenticationConverter(
                new ClientAddressResolver(new ClientAddressProperties(List.of("198.51.100.0/24"))));

        Authentication result = behindProxy.convert(MockServerWebExchange.from(MockServerHttpRequest.get("/api/x")
                .header("X-API-Key", KEY).header("X-Forwarded-For", "192.0.2.1")
                .remoteAddress(new InetSocketAddress("198.51.100.4", 50000)))).block();

        assertThat(((ApiKeyAuthenticationToken) result).clientAddress()).isEqualTo("192.0.2.1");
    }
}
