package com.tomato.live.tracking;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.tracking.TrackingGateway.Out;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Under back-pressure only location updates are dropped; status and the end of stream never are. */
class TrackingOutboxTest {

    final AtomicLong dropped = new AtomicLong();

    private static Out location(int i) {
        return new Out("location", "{\"i\":" + i + "}", true, false);
    }

    @Test
    void fullOutboxDropsNewLocations() {
        var q = new ArrayBlockingQueue<Out>(3);
        for (int i = 0; i < 5; i++) {
            assertThat(TrackingGateway.enqueue(q, location(i), dropped)).isTrue();
        }
        assertThat(q).hasSize(3);
        assertThat(dropped.get()).isEqualTo(2);
    }

    @Test
    void statusEventMakesRoomByDroppingLocationsAndIsKept() {
        var q = new ArrayBlockingQueue<Out>(3);
        q.add(new Out("snapshot", "{}", false, false));
        q.add(location(1));
        q.add(location(2));
        Out delivered = new Out("status", "{\"status\":\"DELIVERED\"}", false, true);

        assertThat(TrackingGateway.enqueue(q, delivered, dropped)).isTrue();
        assertThat(q).extracting(Out::event).containsExactly("snapshot", "status");
    }

    @Test
    void outboxFullOfEventsThatMustNotBeLostAsksToClose() {
        var q = new ArrayBlockingQueue<Out>(2);
        q.add(new Out("snapshot", "{}", false, false));
        q.add(new Out("status", "{}", false, false));

        assertThat(TrackingGateway.enqueue(q, new Out("status", "{}", false, true), dropped)).isFalse();
    }
}
