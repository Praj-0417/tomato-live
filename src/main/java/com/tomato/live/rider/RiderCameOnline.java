package com.tomato.live.rider;

import java.util.UUID;

/** Published when a rider's first ping after silence (or ever) arrives. Dispatch wakes waiting jobs. */
public record RiderCameOnline(UUID riderId) {
}
