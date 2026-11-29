package lk.studylink.shared.model;

import java.util.Objects;

/**
 * Immutable network endpoint representing a discovered or manually entered StudyLink host
 * control address (SRS Section 5.2, F01, F02).
 *
 * @param host IPv4 address or hostname of the StudyLink server
 * @param port TCP room-control port ({@code 1..65535}, default {@code 45401})
 */
public record Endpoint(String host, int port) {

    public Endpoint {
        Objects.requireNonNull(host, "host must not be null");
        host = host.trim();
        if (host.isEmpty()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("port must be 1..65535, found " + port);
        }
    }

    @Override
    public String toString() {
        return host + ":" + port;
    }
}
