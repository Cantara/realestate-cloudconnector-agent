package no.cantara.realestate.cloudconnector.routing;

import com.codahale.metrics.health.HealthCheck;
import no.cantara.realestate.cloudconnector.notifications.NotificationService;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * Stingray health check for the {@link ObservationDistributor}, with edge-triggered notifications
 * and a grace period.
 *
 * <p>Why the grace period: the IoT Hub link drops for 2-5 seconds several times a day and recovers on
 * its own. Reporting each drop as DOWN put a warning and a recovery message in Slack every time and
 * buried the real outages. The distributor is only reported DOWN, and a warning only sent, once it has
 * been unhealthy without interruption for {@code gracePeriod}. During the grace period the result is
 * healthy, but its message tells what is wrong, so a blip is still visible on {@code /health}.
 * A dead distributor thread never recovers on its own, so it is reported at once.
 *
 * <p>Why the service name: Metasys and Desigo connectors both extend this application and may post to
 * the same Slack channel. The name is what tells them apart in the notification.
 *
 * <p>Notifications are edge-triggered: one warning when it goes DOWN, one clear when it recovers.
 *
 * <p>Example:
 * <pre>{@code
 * healthService.registerHealthCheck("ObservationDistributor-isHealthy",
 *         new ObservationDistributorHealthCheck(observationDistributor, notificationService,
 *                 "Metasys-ObservationDistributor", Duration.ofSeconds(60)));
 * }</pre>
 */
public class ObservationDistributorHealthCheck extends HealthCheck {
    public static final String SERVICE_NAME = "ObservationDistributor";
    public static final Duration DEFAULT_GRACE_PERIOD = Duration.ofSeconds(60);

    private final ObservationDistributor distributor;
    private final NotificationService notificationService;
    private final String serviceName;
    private final Duration gracePeriod;
    private final Supplier<Instant> now;
    private Instant unhealthySince;
    private boolean reportedUnhealthy;

    public ObservationDistributorHealthCheck(ObservationDistributor distributor, NotificationService notificationService) {
        this(distributor, notificationService, SERVICE_NAME, DEFAULT_GRACE_PERIOD);
    }

    public ObservationDistributorHealthCheck(ObservationDistributor distributor, NotificationService notificationService,
                                             String serviceName, Duration gracePeriod) {
        this(distributor, notificationService, serviceName, gracePeriod, Instant::now);
    }

    /** Visible for tests, so they control time without sleeping. */
    ObservationDistributorHealthCheck(ObservationDistributor distributor, NotificationService notificationService,
                                      String serviceName, Duration gracePeriod, Supplier<Instant> now) {
        if (gracePeriod == null || gracePeriod.isNegative()) {
            throw new IllegalArgumentException("gracePeriod must be zero or positive, was " + gracePeriod);
        }
        this.distributor = distributor;
        this.notificationService = notificationService;
        this.serviceName = serviceName;
        this.gracePeriod = gracePeriod;
        this.now = now;
    }

    @Override
    protected synchronized Result check() {
        if (distributor.isHealthy()) {
            unhealthySince = null;
            if (reportedUnhealthy) {
                reportedUnhealthy = false;
                if (notificationService != null) {
                    notificationService.clearService(serviceName);
                }
            }
            return Result.healthy();
        }

        String reason = describeUnhealthyReason();
        Instant current = now.get();
        if (unhealthySince == null) {
            unhealthySince = current;
        }
        Duration unhealthyFor = Duration.between(unhealthySince, current);
        boolean graceExpired = unhealthyFor.compareTo(gracePeriod) >= 0;
        if (distributor.isLoopAlive() && !graceExpired) {
            return Result.healthy("Degraded for " + unhealthyFor.toSeconds() + "s (DOWN after "
                    + gracePeriod.toSeconds() + "s): " + reason);
        }

        if (!reportedUnhealthy) {
            reportedUnhealthy = true;
            if (notificationService != null) {
                notificationService.sendWarning(serviceName, reason);
            }
        }
        return Result.unhealthy(reason);
    }

    protected String describeUnhealthyReason() {
        if (!distributor.isLoopAlive()) {
            return "ObservationDistributor thread is not running. Nothing is distributed until the process is restarted.";
        }
        if (distributor.isHandoffFaulted()) {
            return "Distribution service rejects messages (connection not established or unstable). Retrying with backoff.";
        }
        return "A distribution service reports unhealthy (no ack from IoT Hub, circuit breaker open, or link unstable).";
    }
}
