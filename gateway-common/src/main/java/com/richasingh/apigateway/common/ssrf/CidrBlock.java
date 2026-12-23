package com.richasingh.apigateway.common.ssrf;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.Objects;

/**
 * An IPv4 or IPv6 address block such as {@code 10.0.0.0/8} or {@code fc00::/7}.
 *
 * <p>A custom matcher is used because Java's {@code InetAddress.isSiteLocalAddress()} does not cover IPv6 unique
 * local addresses ({@code fc00::/7}). Addresses of the other family never match.
 */
public final class CidrBlock {

    private final byte[] network;
    private final int prefixLength;
    private final String text;

    private CidrBlock(byte[] network, int prefixLength, String text) {
        this.network = network;
        this.prefixLength = prefixLength;
        this.text = text;
    }

    /**
     * @param cidr for example {@code 192.168.0.0/16} or {@code fe80::/10}; host bits must be zero
     * @throws IllegalArgumentException if the text is not a valid block
     */
    public static CidrBlock parse(String cidr) {
        Objects.requireNonNull(cidr, "cidr must not be null");
        String trimmed = cidr.trim();
        int slash = trimmed.indexOf('/');
        if (slash <= 0 || slash == trimmed.length() - 1) {
            throw new IllegalArgumentException("Invalid CIDR block (expected address/prefix): " + cidr);
        }
        String addressText = trimmed.substring(0, slash);
        InetAddress address = IpLiterals.parseIpv4(addressText)
                .or(() -> IpLiterals.parseIpv6(addressText))
                .orElseThrow(() -> new IllegalArgumentException("Invalid CIDR block address: " + cidr));
        byte[] bytes = address.getAddress();
        if (addressText.contains(":") && bytes.length == 4) {
            throw new IllegalArgumentException("Use the IPv4 form for IPv4-mapped blocks: " + cidr);
        }
        int prefix;
        try {
            prefix = Integer.parseInt(trimmed.substring(slash + 1));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid CIDR prefix length: " + cidr, ex);
        }
        if (prefix < 0 || prefix > bytes.length * 8) {
            throw new IllegalArgumentException("CIDR prefix length out of range: " + cidr);
        }
        if (!Arrays.equals(bytes, mask(bytes, prefix))) {
            throw new IllegalArgumentException("CIDR block has host bits set: " + cidr);
        }
        return new CidrBlock(bytes, prefix, addressText + "/" + prefix);
    }

    public boolean contains(InetAddress address) {
        byte[] candidate = address.getAddress();
        return candidate.length == network.length && Arrays.equals(mask(candidate, prefixLength), network);
    }

    private static byte[] mask(byte[] address, int prefix) {
        byte[] masked = address.clone();
        for (int bit = prefix; bit < masked.length * 8; bit++) {
            masked[bit / 8] &= (byte) ~(0x80 >>> (bit % 8));
        }
        return masked;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof CidrBlock that && prefixLength == that.prefixLength
                && Arrays.equals(network, that.network);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(network) + prefixLength;
    }

    @Override
    public String toString() {
        return text;
    }
}
