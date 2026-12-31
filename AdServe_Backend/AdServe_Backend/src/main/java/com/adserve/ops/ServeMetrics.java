package com.adserve.ops;

import com.adserve.serving.domain.ServeOutcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.time.Duration;

/**
 * Serve-path metrics (LLD section 9.3): latency histogram per outcome, and request counts by outcome and no-fill
 * reason, from which the fill rate is derived (filled / total).
 */
public class ServeMetrics {
    private final MeterRegistry registry;

    public ServeMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void record(ServeOutcome outcome, long elapsedNanos) {
        switch (outcome) {
            case ServeOutcome.Filled f -> record("filled", "none", elapsedNanos);
            case ServeOutcome.NoFill n -> record("no_fill", n.reason().name(), elapsedNanos);
        }
    }

    /** A serve that ended in an HTTP error (bad input, bad credentials, dependency down). */
    public void recordError(long elapsedNanos) {
        record("error", "none", elapsedNanos);
    }

    private void record(String outcome, String reason, long elapsedNanos) {
        Timer.builder("adserve.serve.latency")
                .tag("outcome", outcome)
                .publishPercentileHistogram()
                .serviceLevelObjectives(Duration.ofMillis(50), Duration.ofMillis(100))
                .register(registry)
                .record(elapsedNanos, java.util.concurrent.TimeUnit.NANOSECONDS);
        Counter.builder("adserve.serve.requests")
                .tag("outcome", outcome)
                .tag("reason", reason)
                .register(registry)
                .increment();
    }
}
