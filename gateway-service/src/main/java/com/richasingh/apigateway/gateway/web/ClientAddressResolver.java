package com.richasingh.apigateway.gateway.web;

import com.richasingh.apigateway.common.ssrf.CidrBlock;
import com.richasingh.apigateway.common.ssrf.IpAddressLiteral;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;

/**
 * Determines the client's address for the failed-attempt throttle and the stored {@code client_ip}
 * (architecture section 7.5, Phase 11).
 *
 * <ul>
 *   <li>The TCP peer is <b>not</b> a configured trusted proxy (always the case with the default, empty list): the
 *       peer address, whatever {@code X-Forwarded-For} or {@code Forwarded} say.</li>
 *   <li>The peer is a trusted proxy: {@code X-Forwarded-For} is read from right to left (all header lines in
 *       order, comma-separated). Entries that are themselves trusted proxies are skipped; the first one that is not
 *       is the client. The entry a client could have written itself is never preferred over one a trusted proxy
 *       added. If an entry is not an exact IP literal (a host name, a port, {@code unknown}), or there is no header,
 *       the closest address that can be vouched for is used: the last trusted hop. At most
 *       {@value #MAX_FORWARDED_ENTRIES} entries are examined.</li>
 * </ul>
 *
 * <p>Nginx in the Compose deployment overwrites the header with {@code $remote_addr}, so it holds exactly one entry.
 * The RFC 7239 {@code Forwarded} header is never used. Parsing is strict and never performs a DNS lookup.
 */
@Component
@EnableConfigurationProperties(ClientAddressProperties.class)
public class ClientAddressResolver {

    static final String FORWARDED_FOR = "X-Forwarded-For";
    static final int MAX_FORWARDED_ENTRIES = 32;

    private static final Logger log = LoggerFactory.getLogger(ClientAddressResolver.class);

    private final List<CidrBlock> trustedProxies;

    public ClientAddressResolver(ClientAddressProperties properties) {
        this.trustedProxies = properties.trustedBlocks();
        if (trustedProxies.isEmpty()) {
            log.info("No trusted proxies configured: X-Forwarded-For is ignored and the TCP peer is the client");
        } else {
            log.info("X-Forwarded-For is trusted only from these proxies: {}", trustedProxies);
        }
    }

    /** A resolver that trusts no proxy: always the TCP peer address. */
    public static ClientAddressResolver peerOnly() {
        return new ClientAddressResolver(new ClientAddressProperties(List.of()));
    }

    /** @return the client address as text (without an IPv6 zone id), or {@code null} if the peer is unknown */
    public String clientAddress(ServerHttpRequest request) {
        InetSocketAddress remote = request.getRemoteAddress();
        InetAddress peer = remote == null ? null : remote.getAddress();
        if (peer == null) {
            return null;
        }
        if (!isTrusted(peer)) {
            return text(peer);
        }
        List<String> entries = forwardedEntries(request);
        InetAddress current = peer;
        for (int i = entries.size() - 1, examined = 0; i >= 0 && examined < MAX_FORWARDED_ENTRIES; i--, examined++) {
            Optional<InetAddress> hop = IpAddressLiteral.parse(entries.get(i));
            if (hop.isEmpty()) {
                return text(current);
            }
            if (!isTrusted(hop.get())) {
                return text(hop.get());
            }
            current = hop.get();
        }
        return text(current);
    }

    private boolean isTrusted(InetAddress address) {
        for (CidrBlock block : trustedProxies) {
            if (block.contains(address)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> forwardedEntries(ServerHttpRequest request) {
        List<String> entries = new ArrayList<>();
        for (String line : request.getHeaders().getOrEmpty(FORWARDED_FOR)) {
            for (String entry : line.split(",", -1)) {
                entries.add(entry.trim());
            }
        }
        return entries;
    }

    /** The peer address as text in a form PostgreSQL's {@code inet} accepts (no zone id), or {@code null}. */
    public static String peerAddress(InetSocketAddress remote) {
        return remote == null || remote.getAddress() == null ? null : text(remote.getAddress());
    }

    private static String text(InetAddress address) {
        String text = address.getHostAddress();
        int zone = text.indexOf('%');
        return zone >= 0 ? text.substring(0, zone) : text;
    }
}
