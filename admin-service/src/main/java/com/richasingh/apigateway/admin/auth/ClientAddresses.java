package com.richasingh.apigateway.admin.auth;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the servlet's remote address into the throttling bucket used in Redis keys.
 *
 * <ul>
 *   <li>Only the TCP peer address ({@code HttpServletRequest.getRemoteAddr()}) is used; forwarded headers such
 *       as {@code X-Forwarded-For} are never read, so a client cannot choose its own bucket.</li>
 *   <li>The value is parsed as an IP literal (no DNS lookup) and re-formatted, so equivalent spellings share one
 *       bucket: {@code 010.0.0.1} and {@code 10.0.0.1}; {@code ::ffff:10.0.0.1} and {@code 10.0.0.1};
 *       {@code 2001:DB8::1} and {@code 2001:db8:0:0:0:0:0:1}.</li>
 *   <li>IPv6 addresses are grouped by their /64 prefix, because a single client usually controls a whole /64
 *       and could otherwise rotate addresses freely.</li>
 *   <li>The result only ever contains {@code [0-9a-f.:/v]} or the word {@code invalid}, so arbitrary input can
 *       never shape the Redis key.</li>
 * </ul>
 */
public final class ClientAddresses {

    /** Bucket for a remote address that is not an IP literal (not expected from a servlet container). */
    public static final String INVALID = "invalid";

    private static final Pattern IPV4 = Pattern.compile("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})");
    private static final Pattern IPV6_CHARACTERS = Pattern.compile("[0-9A-Fa-f:.]{2,45}");

    private ClientAddresses() {
    }

    /**
     * @return {@code v4:<dotted quad>}, {@code v6:<prefix>/64} or {@value #INVALID}
     */
    public static String bucket(String remoteAddress) {
        if (remoteAddress == null) {
            return INVALID;
        }
        String value = remoteAddress.trim();
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        int zone = value.indexOf('%');
        if (zone >= 0) {
            value = value.substring(0, zone);
        }

        InetAddress address = parse(value);
        if (address instanceof Inet4Address) {
            return "v4:" + address.getHostAddress();
        }
        if (address instanceof Inet6Address) {
            byte[] prefix = Arrays.copyOf(address.getAddress(), 16);
            Arrays.fill(prefix, 8, 16, (byte) 0);
            try {
                return "v6:" + InetAddress.getByAddress(prefix).getHostAddress() + "/64";
            } catch (UnknownHostException ex) {
                return INVALID;
            }
        }
        return INVALID;
    }

    private static InetAddress parse(String value) {
        try {
            Matcher ipv4 = IPV4.matcher(value);
            if (ipv4.matches()) {
                byte[] bytes = new byte[4];
                for (int i = 0; i < 4; i++) {
                    int octet = Integer.parseInt(ipv4.group(i + 1));
                    if (octet > 255) {
                        return null;
                    }
                    bytes[i] = (byte) octet;
                }
                return InetAddress.getByAddress(bytes);
            }
            // Only colon-containing IPv6 literals reach getByName, which parses them without any DNS lookup.
            if (value.indexOf(':') >= 0 && IPV6_CHARACTERS.matcher(value).matches()) {
                return InetAddress.getByName(value);
            }
            return null;
        } catch (UnknownHostException | NumberFormatException ex) {
            return null;
        }
    }
}
