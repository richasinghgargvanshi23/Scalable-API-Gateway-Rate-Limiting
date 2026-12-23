package com.richasingh.apigateway.common.ssrf;

import java.net.InetAddress;
import java.util.Optional;

/**
 * Public entry point to the strict IP-literal parsing used by the SSRF policy: a strict dotted-quad IPv4 literal
 * (no leading zeros, no shortened forms such as {@code 127.1}) or an IPv6 literal without brackets, port or zone id.
 * It never performs a DNS lookup, so it is safe for untrusted text such as an {@code X-Forwarded-For} entry.
 */
public final class IpAddressLiteral {

    private IpAddressLiteral() {
    }

    /**
     * @return the address if {@code text} is exactly an IP literal, otherwise empty (also for {@code null}, host
     *         names, ports and bracketed forms)
     */
    public static Optional<InetAddress> parse(String text) {
        return IpLiterals.parseIpv4(text).or(() -> IpLiterals.parseIpv6(text));
    }
}
