package com.richasingh.apigateway.common.ssrf;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Strict parsing of IP address literals, without any DNS lookup.
 */
final class IpLiterals {

    /** Dotted quad, each octet 0-255 without leading zeros (rejects {@code 0177.0.0.1}, {@code 127.1}, ...). */
    private static final Pattern STRICT_IPV4 = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");

    /** Characters an IPv6 literal may contain (an embedded IPv4 tail uses digits and dots; no zone id). */
    private static final Pattern IPV6_CHARACTERS = Pattern.compile("^[0-9a-fA-F:.]+$");

    private IpLiterals() {
    }

    /**
     * @return the address if {@code text} is a strict dotted-quad IPv4 literal
     */
    static Optional<InetAddress> parseIpv4(String text) {
        if (text == null || !STRICT_IPV4.matcher(text).matches()) {
            return Optional.empty();
        }
        String[] parts = text.split("\\.");
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            bytes[i] = (byte) Integer.parseInt(parts[i]);
        }
        return Optional.of(byAddress(bytes));
    }

    /**
     * @param text an IPv6 literal without brackets
     * @return the address if {@code text} is a valid IPv6 literal. IPv4-mapped literals come back as IPv4 addresses
     *         (Java's behaviour), which the policy then checks as IPv4.
     */
    static Optional<InetAddress> parseIpv6(String text) {
        if (text == null || !text.contains(":") || !IPV6_CHARACTERS.matcher(text).matches()) {
            return Optional.empty();
        }
        try {
            // The bracketed form makes InetAddress treat the text as a literal only: it never falls back to DNS.
            return Optional.of(InetAddress.getByName("[" + text + "]"));
        } catch (UnknownHostException ex) {
            return Optional.empty();
        }
    }

    static InetAddress byAddress(byte[] bytes) {
        try {
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException ex) {
            // Only thrown for an array of illegal length, which callers never pass.
            throw new IllegalArgumentException("Invalid address length: " + bytes.length, ex);
        }
    }

    /** {@code true} for IPv6 addresses (Java turns IPv4-mapped IPv6 into {@code Inet4Address} itself). */
    static boolean isIpv6(InetAddress address) {
        return address instanceof Inet6Address;
    }
}
