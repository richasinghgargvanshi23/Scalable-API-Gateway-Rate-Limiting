package com.richasingh.apigateway.common.ssrf;

import com.richasingh.apigateway.common.ssrf.UnsafeUrlException.Reason;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Decides whether a backend target URL is safe for the gateway to connect to (protection against server-side
 * request forgery). Deny by default, allow explicitly, with an absolute blocklist that always wins.
 *
 * <ol>
 *   <li><b>Syntax:</b> absolute {@code https} URL ({@code http} only when allowed); no user information, query,
 *       fragment or path; port in the allowed set. The host is lower-cased and a trailing dot removed. Numeric hosts
 *       must be strict dotted-quad IPv4 or bracketed IPv6, so obfuscated forms such as {@code 2130706433},
 *       {@code 0177.0.0.1}, {@code 0x7f.1} or {@code 127.1} are refused.</li>
 *   <li><b>Resolution:</b> every A/AAAA record is checked, and the URL is refused if <em>any</em> address is
 *       blocked.</li>
 *   <li><b>Absolute blocklist</b> (never allowlisted): loopback, unspecified, link-local, cloud metadata, multicast,
 *       broadcast and reserved addresses, and the names {@code localhost} and {@code metadata.google.internal}.</li>
 *   <li><b>Default-deny private ranges</b>, allowed only through {@link SsrfSettings#allowedCidrs()}:
 *       {@code 10/8}, {@code 172.16/12}, {@code 192.168/16}, {@code 100.64/10}, {@code 198.18/15},
 *       {@code fc00::/7}.</li>
 *   <li><b>Embedded IPv4</b> in IPv6 (IPv4-mapped, IPv4-compatible, NAT64 {@code 64:ff9b::/96},
 *       6to4 {@code 2002::/16}) is extracted and checked as well.</li>
 * </ol>
 *
 * <p>A check at write time does not stop DNS rebinding (a name that resolves differently later). The gateway
 * therefore applies {@link #checkSyntax(String)} when it loads routes (no DNS) and
 * {@link #checkHostName(String)} plus {@link #checkAddress(InetAddress)} to every address its non-blocking resolver
 * returns at connection time, so the address that is actually connected to is the address that was checked.
 */
public final class UrlSafetyPolicy {

    private static final List<CidrBlock> ABSOLUTE_BLOCKLIST = blocks(
            "127.0.0.0/8", "0.0.0.0/8", "169.254.0.0/16", "100.100.100.200/32", "224.0.0.0/4", "240.0.0.0/4",
            "::1/128", "::/128", "fe80::/10", "fd00:ec2::254/128", "ff00::/8");

    private static final List<CidrBlock> DEFAULT_DENY = blocks(
            "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10", "198.18.0.0/15", "fc00::/7");

    /** Part of the absolute blocklist that {@link SsrfSettings#allowLoopback()} can open for development. */
    private static final List<CidrBlock> LOOPBACK = blocks("127.0.0.0/8", "::1/128");

    private static final Set<String> BLOCKED_HOST_NAMES = Set.of("localhost", "metadata.google.internal");

    /** Lower-case DNS name: labels of 1-63 letters, digits and inner hyphens. */
    private static final Pattern HOST_NAME = Pattern.compile(
            "^(?=.{1,253}$)[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$");

    private static final Pattern ALL_DIGITS = Pattern.compile("^[0-9]+$");

    private final SsrfSettings settings;
    private final HostResolver resolver;

    public UrlSafetyPolicy(SsrfSettings settings, HostResolver resolver) {
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
        this.resolver = Objects.requireNonNull(resolver, "resolver must not be null");
    }

    /** A URL that passed every check, with the addresses that were checked. */
    public record SafeUrl(URI uri, String host, int port, List<InetAddress> addresses) {

        public SafeUrl {
            addresses = List.copyOf(addresses);
        }
    }

    /** A target URL whose syntax passed every check (see {@link #checkSyntax(String)}); nothing was resolved. */
    public record TargetSyntax(URI uri, String host, int port) {
    }

    /**
     * @return the checked URL
     * @throws UnsafeUrlException if the URL must not be used as a backend target
     */
    public SafeUrl check(String url) {
        TargetSyntax target = checkSyntax(url);
        List<InetAddress> addresses = addressesOf(target.host());
        for (InetAddress address : addresses) {
            checkAddress(address);
        }
        return new SafeUrl(target.uri(), target.host(), target.port(), addresses);
    }

    /**
     * Every check that needs no DNS: URL syntax, scheme, port, host syntax, blocked host names, and the address
     * itself when the host is an IP literal. Never blocks, so it is safe on an event-loop thread.
     *
     * @throws UnsafeUrlException if the URL must not be used as a backend target
     */
    public TargetSyntax checkSyntax(String url) {
        if (url == null || url.isBlank() || !url.equals(url.strip())) {
            throw new UnsafeUrlException(Reason.INVALID_SYNTAX);
        }
        URI uri = parse(url);
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !(scheme.equals("http") && settings.allowHttp())) {
            throw new UnsafeUrlException(Reason.SCHEME_NOT_ALLOWED);
        }
        if (uri.getRawUserInfo() != null || uri.getRawAuthority().contains("@")) {
            throw new UnsafeUrlException(Reason.USERINFO_NOT_ALLOWED);
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new UnsafeUrlException(Reason.QUERY_OR_FRAGMENT_NOT_ALLOWED);
        }
        String path = uri.getRawPath();
        if (path != null && !path.isEmpty() && !path.equals("/")) {
            throw new UnsafeUrlException(Reason.PATH_NOT_ALLOWED);
        }
        int port = uri.getPort() == -1 ? (scheme.equals("https") ? 443 : 80) : uri.getPort();
        if (!settings.allowedPorts().contains(port)) {
            throw new UnsafeUrlException(Reason.PORT_NOT_ALLOWED);
        }

        String host = normaliseHost(uri.getHost());
        literalAddress(host).ifPresentOrElse(this::checkAddress, () -> checkHostName(host));
        return new TargetSyntax(uri, host, port);
    }

    /**
     * Checks a host name before it is resolved: DNS-name syntax and the blocked names. An IP literal (dotted quad,
     * or IPv6 with or without brackets) is checked as an address instead.
     *
     * @throws UnsafeUrlException if the host must not be connected to
     */
    public void checkHostName(String host) {
        if (host == null) {
            throw new UnsafeUrlException(Reason.INVALID_HOST);
        }
        String normalised = normaliseHost(host);
        if (!normalised.startsWith("[") && normalised.contains(":")) {
            normalised = "[" + normalised + "]";
        }
        Optional<InetAddress> literal = literalAddress(normalised);
        if (literal.isPresent()) {
            checkAddress(literal.get());
            return;
        }
        if (!HOST_NAME.matcher(normalised).matches()) {
            throw new UnsafeUrlException(Reason.INVALID_HOST);
        }
        boolean loopbackName = normalised.equals("localhost") || normalised.endsWith(".localhost");
        if (loopbackName ? !settings.allowLoopback() : BLOCKED_HOST_NAMES.contains(normalised)) {
            throw new UnsafeUrlException(Reason.BLOCKED_HOST_NAME);
        }
    }

    /**
     * Checks one resolved address (and any IPv4 address embedded in it) against the absolute blocklist and the
     * default-deny private ranges.
     *
     * @throws UnsafeUrlException if the address must not be connected to
     */
    public void checkAddress(InetAddress address) {
        Objects.requireNonNull(address, "address must not be null");
        if (settings.allowLoopback() && matchesAny(LOOPBACK, address)) {
            // Development opt-in. Checked on the address itself: ::1 would otherwise also be read as the
            // IPv4-compatible form of 0.0.0.1, which is in the blocked 0.0.0.0/8.
            return;
        }
        List<InetAddress> candidates = new ArrayList<>(2);
        candidates.add(address);
        embeddedIpv4(address).ifPresent(candidates::add);

        for (InetAddress candidate : candidates) {
            boolean openedLoopback = settings.allowLoopback() && matchesAny(LOOPBACK, candidate);
            if (matchesAny(ABSOLUTE_BLOCKLIST, candidate) && !openedLoopback) {
                throw new UnsafeUrlException(Reason.BLOCKED_ADDRESS);
            }
        }
        for (InetAddress candidate : candidates) {
            if (matchesAny(DEFAULT_DENY, candidate) && !matchesAny(settings.allowedCidrs(), candidate)) {
                throw new UnsafeUrlException(Reason.PRIVATE_ADDRESS_NOT_ALLOWED);
            }
        }
    }

    private static URI parse(String url) {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException ex) {
            throw new UnsafeUrlException(Reason.INVALID_SYNTAX);
        }
        if (!uri.isAbsolute() || uri.isOpaque() || uri.getRawAuthority() == null) {
            throw new UnsafeUrlException(Reason.INVALID_SYNTAX);
        }
        if (uri.getHost() == null) {
            // Registry-based authority (for example an underscore in the name) or an unparsable host.
            throw new UnsafeUrlException(Reason.INVALID_HOST);
        }
        return uri;
    }

    private static String normaliseHost(String rawHost) {
        String host = rawHost.toLowerCase(Locale.ROOT);
        if (host.endsWith(".") && !host.startsWith("[")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.isEmpty()) {
            throw new UnsafeUrlException(Reason.INVALID_HOST);
        }
        return host;
    }

    /**
     * The address of an IP-literal host (bracketed IPv6, or a strict dotted quad), or empty for a DNS name.
     *
     * @throws UnsafeUrlException if the host looks numeric but is not a strict literal
     */
    private static Optional<InetAddress> literalAddress(String host) {
        if (host.startsWith("[")) {
            if (!host.endsWith("]")) {
                throw new UnsafeUrlException(Reason.INVALID_HOST);
            }
            return Optional.of(IpLiterals.parseIpv6(host.substring(1, host.length() - 1))
                    .orElseThrow(() -> new UnsafeUrlException(Reason.INVALID_HOST)));
        }
        if (looksNumeric(host)) {
            return Optional.of(IpLiterals.parseIpv4(host)
                    .orElseThrow(() -> new UnsafeUrlException(Reason.INVALID_HOST)));
        }
        return Optional.empty();
    }

    private List<InetAddress> addressesOf(String host) {
        Optional<InetAddress> literal = literalAddress(host);
        if (literal.isPresent()) {
            return List.of(literal.get());
        }
        checkHostName(host);
        List<InetAddress> resolved;
        try {
            resolved = resolver.resolve(host);
        } catch (UnknownHostException ex) {
            throw new UnsafeUrlException(Reason.UNRESOLVABLE_HOST);
        }
        if (resolved == null || resolved.isEmpty()) {
            throw new UnsafeUrlException(Reason.UNRESOLVABLE_HOST);
        }
        return resolved;
    }

    /**
     * A host whose last label is all digits, or that uses hexadecimal notation, is an IP literal attempt: no real
     * top-level domain is numeric. Such hosts must be strict dotted quads.
     */
    private static boolean looksNumeric(String host) {
        String lastLabel = host.substring(host.lastIndexOf('.') + 1);
        return ALL_DIGITS.matcher(lastLabel).matches() || host.startsWith("0x") || host.contains(".0x");
    }


    /**
     * IPv4 address carried inside an IPv6 address: IPv4-mapped {@code ::ffff:a.b.c.d}, IPv4-compatible
     * {@code ::a.b.c.d}, NAT64 {@code 64:ff9b::a.b.c.d} and 6to4 {@code 2002:aabb:ccdd::}.
     */
    static Optional<InetAddress> embeddedIpv4(InetAddress address) {
        if (!IpLiterals.isIpv6(address)) {
            return Optional.empty();
        }
        byte[] b = address.getAddress();
        if (b[0] == 0x20 && b[1] == 0x02) {
            return Optional.of(IpLiterals.byAddress(new byte[] {b[2], b[3], b[4], b[5]}));
        }
        boolean firstTenZero = allZero(b, 0, 10);
        boolean mapped = firstTenZero && b[10] == (byte) 0xff && b[11] == (byte) 0xff;
        boolean compatible = firstTenZero && b[10] == 0 && b[11] == 0 && !allZero(b, 12, 16);
        boolean nat64 = b[0] == 0x00 && b[1] == 0x64 && b[2] == (byte) 0xff && b[3] == (byte) 0x9b
                && allZero(b, 4, 12);
        if (mapped || compatible || nat64) {
            return Optional.of(IpLiterals.byAddress(new byte[] {b[12], b[13], b[14], b[15]}));
        }
        return Optional.empty();
    }

    private static boolean allZero(byte[] bytes, int fromInclusive, int toExclusive) {
        for (int i = fromInclusive; i < toExclusive; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesAny(List<CidrBlock> blocks, InetAddress address) {
        for (CidrBlock block : blocks) {
            if (block.contains(address)) {
                return true;
            }
        }
        return false;
    }

    private static List<CidrBlock> blocks(String... cidrs) {
        List<CidrBlock> blocks = new ArrayList<>(cidrs.length);
        for (String cidr : cidrs) {
            blocks.add(CidrBlock.parse(cidr));
        }
        return List.copyOf(blocks);
    }
}
