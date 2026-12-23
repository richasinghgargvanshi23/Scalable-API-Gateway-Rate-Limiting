package com.richasingh.apigateway.admin.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Limits the size of {@code POST /api/v1/auth/login} request bodies ({@code admin.security.login.max-request-size},
 * default 2 KB), before any JSON parsing.
 *
 * <ul>
 *   <li>A declared {@code Content-Length} above the limit is rejected immediately with {@code 413}.</li>
 *   <li>A body without a declared length (chunked transfer encoding) is counted while it is read; reading past the
 *       limit throws {@link RequestBodyTooLargeException}, which the login error handler turns into {@code 413}.</li>
 * </ul>
 * Other requests are not affected. {@link SecurityConfiguration} installs it as the first filter of the security
 * chain (not as a separate servlet filter bean), so oversized bodies cost nothing further.
 */
public class LoginBodySizeLimitFilter extends OncePerRequestFilter {

    private final long maxBytes;
    private final ProblemJsonWriter writer;

    public LoginBodySizeLimitFilter(AdminSecurityProperties properties, JsonMapper jsonMapper) {
        this.maxBytes = properties.login().maxRequestSize().toBytes();
        this.writer = new ProblemJsonWriter(jsonMapper);
    }

    /**
     * Uses {@link SecurityConfiguration#LOGIN_REQUEST}, the same matcher as the public login rule. It compares the
     * decoded path, so percent-encoded spellings such as {@code /api/v1/%61uth/login} are limited as well.
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !SecurityConfiguration.LOGIN_REQUEST.matches(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > maxBytes) {
            writer.write(request, response, HttpStatus.CONTENT_TOO_LARGE,
                    "The request body must not exceed " + maxBytes + " bytes");
            return;
        }
        chain.doFilter(new LimitedBodyRequest(request, maxBytes), response);
    }

    /** Request whose body stream fails once more than {@code maxBytes} have been read. */
    static final class LimitedBodyRequest extends HttpServletRequestWrapper {

        private final long maxBytes;
        private ServletInputStream stream;

        LimitedBodyRequest(HttpServletRequest request, long maxBytes) {
            super(request);
            this.maxBytes = maxBytes;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (stream == null) {
                stream = new LimitedInputStream(super.getInputStream(), maxBytes);
            }
            return stream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            String encoding = getCharacterEncoding();
            Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }

    /** Counts bytes read from the underlying stream and fails past the limit. */
    static final class LimitedInputStream extends ServletInputStream {

        private final ServletInputStream delegate;
        private final long maxBytes;
        private long bytesRead;

        LimitedInputStream(ServletInputStream delegate, long maxBytes) {
            this.delegate = delegate;
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            int value = delegate.read();
            if (value >= 0) {
                count(1);
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = delegate.read(buffer, offset, length);
            if (read > 0) {
                count(read);
            }
            return read;
        }

        private void count(int read) throws RequestBodyTooLargeException {
            bytesRead += read;
            if (bytesRead > maxBytes) {
                throw new RequestBodyTooLargeException(maxBytes);
            }
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            delegate.setReadListener(listener);
        }
    }
}
