package com.richasingh.apigateway.gateway.observability;

import com.richasingh.apigateway.gateway.web.GatewayOutcome;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Parses the Prometheus text exposition format (version 0.0.4) into samples, so tests can check every label of the
 * complete scrape. Comment lines ({@code # HELP}, {@code # TYPE}) are skipped.
 */
final class PrometheusScrape {

    /**
     * Every label name the gateway's scrape may contain, each with a bounded set of values. Gateway meters use
     * {@code application}, {@code route}, {@code method}, {@code outcome}, {@code status_class}, {@code scope},
     * {@code result} and {@code type}; Resilience4j uses {@code name}, {@code state}, {@code kind} and
     * {@code group}; the rest come from the standard meters and observations of Spring Boot: JVM and process,
     * logging, the HTTP server (templated {@code uri}), Spring Security's filter-chain observations, and the Redis
     * client ({@code db_operation} is the Redis command name). No label identifies a client, service, key, request,
     * path, address, port or backend.
     */
    static final Set<String> ALLOWED_GATEWAY_LABELS = Set.of(
            "application", "route", "method", "outcome", "status_class", "scope", "result", "type",
            "name", "state", "kind", "group",
            "le", "quantile",
            "area", "id", "level", "gc", "action", "cause", "pool", "compiler", "vendor", "runtime", "version",
            "main_application_class",
            "uri", "status", "exception", "error",
            "db_system", "db_operation", "net_transport",
            "spring_security_authentication_type", "spring_security_authorization_decision",
            "spring_security_filterchain_position", "spring_security_filterchain_size", "spring_security_object",
            "spring_security_reached_filter_name", "spring_security_reached_filter_section");

    /** {@code outcome} values: the gateway outcomes, plus Spring Boot's HTTP outcome classes. */
    static final Set<String> ALLOWED_OUTCOMES;

    static {
        Set<String> outcomes = new TreeSet<>(Arrays.stream(GatewayOutcome.values()).map(Enum::name).toList());
        Arrays.stream(GatewayMetrics.RateLimitOutcome.values()).map(Enum::name).forEach(outcomes::add);
        outcomes.addAll(List.of("INFORMATIONAL", "SUCCESS", "REDIRECTION", "CLIENT_ERROR", "SERVER_ERROR", "UNKNOWN"));
        ALLOWED_OUTCOMES = Set.copyOf(outcomes);
    }

    private static final Pattern SAMPLE = Pattern.compile("([a-zA-Z_:][a-zA-Z0-9_:]*)(?:\\{(.*)})?\\s+(\\S+)(?:\\s+\\S+)?");
    private static final Pattern LABEL = Pattern.compile("([a-zA-Z_][a-zA-Z0-9_]*)=\"((?:[^\"\\\\]|\\\\.)*)\"");

    record Sample(String name, Map<String, String> labels, String value) {
    }

    private PrometheusScrape() {
    }

    static List<Sample> parse(String scrape) {
        List<Sample> samples = new ArrayList<>();
        for (String line : scrape.split("\n")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            Matcher sample = SAMPLE.matcher(line.strip());
            if (!sample.matches()) {
                throw new IllegalArgumentException("Not a Prometheus sample line: " + line);
            }
            Map<String, String> labels = new LinkedHashMap<>();
            if (sample.group(2) != null) {
                Matcher label = LABEL.matcher(sample.group(2));
                while (label.find()) {
                    labels.put(label.group(1), label.group(2).replace("\\\"", "\"").replace("\\n", "\n")
                            .replace("\\\\", "\\"));
                }
            }
            samples.add(new Sample(sample.group(1), labels, sample.group(3)));
        }
        return samples;
    }

    /** All values of one label across the samples. */
    static Set<String> values(List<Sample> samples, String label) {
        return values(samples, sample -> true, label);
    }

    static Set<String> values(List<Sample> samples, Predicate<Sample> filter, String label) {
        return samples.stream().filter(filter).map(sample -> sample.labels().get(label))
                .filter(value -> value != null).collect(Collectors.toCollection(TreeSet::new));
    }
}
