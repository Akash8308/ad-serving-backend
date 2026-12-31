package com.adserve.config;

import com.adserve.events.outbox.OutboxMaintenance;
import com.adserve.events.outbox.OutboxRelay;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

import java.time.Duration;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * All background jobs (LLD section 9). Registered programmatically so intervals can be typed Durations ("30s",
 * "200ms"); the jobs that exist only with PostgreSQL + Kafka are looked up through ObjectProvider and skipped in the
 * "memory" profile. Every job is fixed-delay, so a slow run never overlaps the next one on the same instance;
 * cross-instance safety comes from SKIP LOCKED in the SQL, not from the scheduler.
 * <p>
 * adserve.scheduling.enabled=false turns every job off (used by tests that drive the jobs by hand).
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix = "adserve.scheduling", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig implements SchedulingConfigurer {
    private static final Logger LOG = Logger.getLogger(SchedulingConfig.class.getName());

    private final ReservationExpirySweeper sweeper;
    private final BudgetProperties budget;
    private final EventsProperties events;
    private final ObjectProvider<OutboxRelay> relay;
    private final ObjectProvider<OutboxMaintenance> maintenance;

    public SchedulingConfig(ReservationExpirySweeper sweeper, BudgetProperties budget, EventsProperties events,
                            ObjectProvider<OutboxRelay> relay, ObjectProvider<OutboxMaintenance> maintenance) {
        this.sweeper = sweeper;
        this.budget = budget;
        this.events = events;
        this.relay = relay;
        this.maintenance = maintenance;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        add(registrar, "reservation-expiry", sweeper::sweep, budget.expirySweepInterval());
        relay.ifAvailable(r -> add(registrar, "outbox-relay", r::relayOnce, events.outboxPollInterval()));
        maintenance.ifAvailable(m -> {
            add(registrar, "outbox-purge", m::purge, events.purgeInterval());
            add(registrar, "outbox-gauges", m::refreshGauges, events.lagRefreshInterval());
        });
    }

    private static void add(ScheduledTaskRegistrar registrar, String name, Runnable job, Duration interval) {
        registrar.addFixedDelayTask(() -> {
            try {
                job.run();
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "scheduled job " + name + " failed; it runs again in " + interval, e);
            }
        }, interval);
    }
}
