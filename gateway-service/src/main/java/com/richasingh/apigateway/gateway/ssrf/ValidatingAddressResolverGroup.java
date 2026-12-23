package com.richasingh.apigateway.gateway.ssrf;

import com.richasingh.apigateway.common.ssrf.UnsafeUrlException;
import com.richasingh.apigateway.common.ssrf.UrlSafetyPolicy;
import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Connection-time SSRF protection (architecture section 8.1, layer 3). The gateway's HTTP client resolves every
 * backend host through this group, so the address a connection is actually opened to is the address that was
 * checked. A DNS answer that changed after the admin API accepted the URL (DNS rebinding) is therefore caught.
 *
 * <ul>
 *   <li>Resolution itself is delegated to a non-blocking resolver (Netty's asynchronous DNS client in production),
 *       so no event-loop thread ever blocks.</li>
 *   <li>Every address is validated, even ones that look resolved already (IP literals): {@code isResolved} always
 *       answers {@code false}, so nothing bypasses the check.</li>
 *   <li>If <em>any</em> address of a multi-address answer is blocked, the whole resolution fails, matching the
 *       write-time rule. Only the validated addresses are handed to the connector; nothing is resolved twice.</li>
 * </ul>
 */
public final class ValidatingAddressResolverGroup extends AddressResolverGroup<InetSocketAddress> {

    private static final Logger log = LoggerFactory.getLogger(ValidatingAddressResolverGroup.class);

    private final AddressResolverGroup<InetSocketAddress> delegate;
    private final UrlSafetyPolicy policy;

    public ValidatingAddressResolverGroup(AddressResolverGroup<InetSocketAddress> delegate, UrlSafetyPolicy policy) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
    }

    @Override
    protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
        return new ValidatingAddressResolver(executor, delegate.getResolver(executor), policy);
    }

    @Override
    public void close() {
        try {
            super.close();
        } finally {
            delegate.close();
        }
    }

    static final class ValidatingAddressResolver extends AbstractAddressResolver<InetSocketAddress> {

        private final AddressResolver<InetSocketAddress> delegate;
        private final UrlSafetyPolicy policy;

        ValidatingAddressResolver(EventExecutor executor, AddressResolver<InetSocketAddress> delegate,
                                  UrlSafetyPolicy policy) {
            super(executor, InetSocketAddress.class);
            this.delegate = delegate;
            this.policy = policy;
        }

        /** Never trust an address as "already resolved": IP literals must be validated too. */
        @Override
        protected boolean doIsResolved(InetSocketAddress address) {
            return false;
        }

        @Override
        protected void doResolve(InetSocketAddress address, Promise<InetSocketAddress> promise) {
            Promise<List<InetSocketAddress>> all = executor().newPromise();
            all.addListener((Future<List<InetSocketAddress>> done) -> {
                if (done.isSuccess()) {
                    promise.trySuccess(done.getNow().getFirst());
                } else {
                    promise.tryFailure(done.cause());
                }
            });
            doResolveAll(address, all);
        }

        @Override
        protected void doResolveAll(InetSocketAddress address, Promise<List<InetSocketAddress>> promise) {
            String host = address.getHostString();
            try {
                policy.checkHostName(host);
            } catch (UnsafeUrlException ex) {
                promise.tryFailure(refused(host, ex));
                return;
            }
            if (!address.isUnresolved()) {
                validate(host, List.of(address), promise);
                return;
            }
            delegate.resolveAll(address).addListener((Future<List<InetSocketAddress>> resolved) -> {
                if (resolved.isSuccess()) {
                    validate(host, resolved.getNow(), promise);
                } else {
                    promise.tryFailure(resolved.cause());
                }
            });
        }

        private void validate(String host, List<InetSocketAddress> addresses,
                              Promise<List<InetSocketAddress>> promise) {
            if (addresses == null || addresses.isEmpty()) {
                promise.tryFailure(new java.net.UnknownHostException("No address for the backend host"));
                return;
            }
            try {
                for (InetSocketAddress address : addresses) {
                    if (address.isUnresolved()) {
                        throw new UnsafeUrlException(UnsafeUrlException.Reason.UNRESOLVABLE_HOST);
                    }
                    policy.checkAddress(address.getAddress());
                }
            } catch (UnsafeUrlException ex) {
                promise.tryFailure(refused(host, ex));
                return;
            }
            promise.trySuccess(List.copyOf(addresses));
        }

        private static BlockedDestinationException refused(String host, UnsafeUrlException ex) {
            // Operators need the host to fix the configuration; it is logged server-side only, never returned.
            log.warn("Connection to backend host '{}' refused at connection time by the SSRF policy: {}", host,
                    ex.getReason());
            return new BlockedDestinationException(ex.getReason());
        }

        @Override
        public void close() {
            // The delegate resolver belongs to the delegate group, which closes it.
        }
    }
}
