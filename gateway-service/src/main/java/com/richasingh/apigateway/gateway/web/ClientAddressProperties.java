package com.richasingh.apigateway.gateway.web;

import com.richasingh.apigateway.common.ssrf.CidrBlock;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Which caller address the gateway uses for the failed-attempt throttle and the stored {@code client_ip}
 * ({@code gateway.client-address.*}, architecture section 7.5).
 *
 * @param trustedProxies CIDR blocks of the reverse proxies (for example Nginx) whose {@code X-Forwarded-For} header
 *                       is believed. Empty (the default): the header is never used and the TCP peer address is the
 *                       client. Only explicitly listed blocks are trusted; a block covering every address
 *                       ({@code 0.0.0.0/0}, {@code ::/0}) is refused, because it would let any caller choose its
 *                       own address. An invalid block stops the gateway at startup.
 */
@ConfigurationProperties("gateway.client-address")
public record ClientAddressProperties(@DefaultValue("") List<String> trustedProxies) {

    public ClientAddressProperties {
        trustedProxies = trustedProxies == null ? List.of() : trustedProxies.stream()
                .map(String::trim)
                .filter(entry -> !entry.isEmpty())
                .toList();
        for (String entry : trustedProxies) {
            CidrBlock block;
            try {
                block = CidrBlock.parse(entry);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(
                        "gateway.client-address.trusted-proxies contains an invalid CIDR block: " + entry, ex);
            }
            if (block.toString().endsWith("/0")) {
                throw new IllegalArgumentException("gateway.client-address.trusted-proxies must not trust every "
                        + "address (" + entry + "); list only the reverse proxies' own addresses");
            }
        }
    }

    /** The trusted blocks, parsed. */
    public List<CidrBlock> trustedBlocks() {
        return trustedProxies.stream().map(CidrBlock::parse).toList();
    }
}
