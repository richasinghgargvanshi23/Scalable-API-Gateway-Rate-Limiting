package com.richasingh.apigateway.gateway.ssrf;

import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A scripted, non-blocking DNS for tests. Each host has a queue of answers: every lookup takes the next answer and
 * the last answer repeats, which simulates DNS rebinding (a name that resolves to a different address later).
 * IP literals are answered directly, like a real resolver. Unknown names fail with {@link UnknownHostException}.
 */
public final class FakeDnsResolverGroup extends AddressResolverGroup<InetSocketAddress> {

    private final Map<String, Deque<List<String>>> answers = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> lookups = new ConcurrentHashMap<>();

    /** Scripts the answers for a host: one list of addresses per lookup, the last one repeating. */
    @SafeVarargs
    public final FakeDnsResolverGroup answer(String host, List<String>... answersInOrder) {
        answers.put(host, new ArrayDeque<>(List.of(answersInOrder)));
        lookups.remove(host);
        return this;
    }

    public int lookups(String host) {
        AtomicInteger count = lookups.get(host);
        return count == null ? 0 : count.get();
    }

    private synchronized List<String> next(String host) {
        Deque<List<String>> queue = answers.get(host);
        if (queue == null || queue.isEmpty()) {
            return null;
        }
        return queue.size() > 1 ? queue.poll() : queue.peek();
    }

    @Override
    protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
        return new AbstractAddressResolver<>(executor, InetSocketAddress.class) {

            @Override
            protected boolean doIsResolved(InetSocketAddress address) {
                return !address.isUnresolved();
            }

            @Override
            protected void doResolve(InetSocketAddress address, Promise<InetSocketAddress> promise) throws Exception {
                promise.setSuccess(lookup(address).getFirst());
            }

            @Override
            protected void doResolveAll(InetSocketAddress address, Promise<List<InetSocketAddress>> promise) {
                try {
                    promise.setSuccess(lookup(address));
                } catch (UnknownHostException ex) {
                    promise.setFailure(ex);
                }
            }
        };
    }

    private List<InetSocketAddress> lookup(InetSocketAddress address) throws UnknownHostException {
        String host = address.getHostString();
        byte[] literal = NetUtil.createByteArrayFromIpAddressString(host);
        if (literal != null) {
            return List.of(new InetSocketAddress(InetAddress.getByAddress(host, literal), address.getPort()));
        }
        lookups.computeIfAbsent(host, h -> new AtomicInteger()).incrementAndGet();
        List<String> answer = next(host);
        if (answer == null) {
            throw new UnknownHostException("No fake DNS answer");
        }
        List<InetSocketAddress> resolved = new ArrayList<>();
        for (String ip : answer) {
            resolved.add(new InetSocketAddress(
                    InetAddress.getByAddress(host, NetUtil.createByteArrayFromIpAddressString(ip)),
                    address.getPort()));
        }
        return resolved;
    }
}
