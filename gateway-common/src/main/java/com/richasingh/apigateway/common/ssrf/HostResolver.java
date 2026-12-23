package com.richasingh.apigateway.common.ssrf;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

/**
 * Resolves a host name to all of its addresses. Injectable so tests can simulate DNS answers, including a name
 * that resolves to a private or loopback address.
 */
@FunctionalInterface
public interface HostResolver {

    /** The operating system's resolver (all A and AAAA records). */
    HostResolver SYSTEM = host -> List.of(InetAddress.getAllByName(host));

    /**
     * @return every address the name resolves to
     * @throws UnknownHostException if the name does not resolve
     */
    List<InetAddress> resolve(String host) throws UnknownHostException;
}
