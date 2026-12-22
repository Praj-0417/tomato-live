package com.tomato.live.dispatch;

import com.tomato.live.rider.RiderCameOnline;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Orders waiting for a rider back off up to 15 s between searches; when a rider comes
 * online they are retried at once instead. Offline → online transitions are rare (not one
 * per ping), so this UPDATE is cheap.
 */
@Component
class RiderOnlineListener {

    private final DispatchJobRepository jobs;

    RiderOnlineListener(DispatchJobRepository jobs) {
        this.jobs = jobs;
    }

    @EventListener
    void onRiderOnline(RiderCameOnline e) {
        jobs.wakeJobsWaitingForRiders();
    }
}
