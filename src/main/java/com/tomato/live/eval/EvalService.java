package com.tomato.live.eval;

import com.tomato.live.auth.AuthProperties;
import com.tomato.live.auth.Role;
import com.tomato.live.auth.TokenService;
import com.tomato.live.common.AfterCommit;
import com.tomato.live.eval.EvalDtos.Actor;
import com.tomato.live.eval.EvalDtos.ActorsRequest;
import com.tomato.live.eval.EvalDtos.ActorsResponse;
import com.tomato.live.eval.EvalDtos.RiderActor;
import com.tomato.live.rider.RiderPresence;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import com.tomato.live.rider.RiderCameOnline;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creates test actors for the graders: riders ONLINE within ~1.5 km of {@code near}
 * (so the first dispatch radius already finds them), restaurants within ~1 km and
 * customers within ~3 km. Riders become visible to dispatch only after the commit.
 */
@Service
public class EvalService {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TokenService tokens;
    private final AuthProperties authProps;
    private final RiderPresence presence;

    private final ApplicationEventPublisher events;

    public EvalService(JdbcTemplate jdbc, TransactionTemplate tx, TokenService tokens, AuthProperties authProps,
                       RiderPresence presence, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.tokens = tokens;
        this.authProps = authProps;
        this.presence = presence;
        this.events = events;
    }

    public ActorsResponse create(ActorsRequest req) {
        int nRiders = req.riders() == null ? 0 : req.riders();
        int nRestaurants = req.restaurants() == null ? 0 : req.restaurants();
        int nCustomers = req.customers() == null ? 0 : req.customers();
        int capacity = req.riderCapacity() == null ? 2 : req.riderCapacity();
        double lat = req.near().lat();
        double lng = req.near().lng();
        String batch = UUID.randomUUID().toString().substring(0, 8);

        return tx.execute(s -> {
            List<RiderActor> riders = new ArrayList<>();
            List<double[]> riderPoints = new ArrayList<>();
            for (int i = 0; i < nRiders; i++) {
                UUID id = UUID.randomUUID();
                insertUser(id, Role.RIDER, "Eval rider " + batch + "-" + (i + 1), null);
                jdbc.update("INSERT INTO riders (id, capacity, status) VALUES (?, ?, 'ONLINE')", id, capacity);
                riders.add(new RiderActor(id, tokens.issue(id, Role.RIDER, authProps.evalTokenTtl()), capacity));
                riderPoints.add(jitter(lat, lng, 1500));
            }
            List<Actor> restaurants = new ArrayList<>();
            for (int i = 0; i < nRestaurants; i++) {
                UUID id = UUID.randomUUID();
                double[] p = jitter(lat, lng, 1000);
                insertUser(id, Role.RESTAURANT, "Eval restaurant " + batch + "-" + (i + 1), null);
                jdbc.update("INSERT INTO restaurants (id, name, lat, lng) VALUES (?, ?, ?, ?)", id,
                        "Eval restaurant " + batch + "-" + (i + 1), p[0], p[1]);
                restaurants.add(new Actor(id, tokens.issue(id, Role.RESTAURANT, authProps.evalTokenTtl())));
            }
            List<Actor> customers = new ArrayList<>();
            for (int i = 0; i < nCustomers; i++) {
                UUID id = UUID.randomUUID();
                insertUser(id, Role.CUSTOMER, "Eval customer " + batch + "-" + (i + 1), jitter(lat, lng, 3000));
                customers.add(new Actor(id, tokens.issue(id, Role.CUSTOMER, authProps.evalTokenTtl())));
            }
            AfterCommit.run(() -> {
                long now = System.currentTimeMillis();
                for (int i = 0; i < riders.size(); i++) {
                    presence.record(riders.get(i).id(), riderPoints.get(i)[0], riderPoints.get(i)[1], now, null);
                }
                if (!riders.isEmpty()) {
                    events.publishEvent(new RiderCameOnline(riders.get(0).id())); // wake orders waiting for riders
                }
            });
            return new ActorsResponse(riders, restaurants, customers);
        });
    }

    private void insertUser(UUID id, Role role, String name, double[] home) {
        jdbc.update("INSERT INTO users (id, role, name, home_lat, home_lng) VALUES (?, ?, ?, ?, ?)", id, role.name(), name,
                home == null ? null : home[0], home == null ? null : home[1]);
    }

    /** A uniformly random point within radiusMeters of (lat, lng). */
    static double[] jitter(double lat, double lng, double radiusMeters) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double r = radiusMeters * Math.sqrt(rnd.nextDouble());
        double theta = rnd.nextDouble() * 2 * Math.PI;
        double dLat = (r * Math.cos(theta)) / 111_320d;
        double dLng = (r * Math.sin(theta)) / (111_320d * Math.cos(Math.toRadians(lat)));
        // Redis GEO only stores latitudes within ±85.05112878 (and longitudes within ±180)
        double outLat = Math.max(-85.05, Math.min(85.05, lat + dLat));
        double outLng = lng + dLng;
        outLng = outLng > 180 ? outLng - 360 : outLng < -180 ? outLng + 360 : outLng;
        return new double[]{outLat, outLng};
    }
}
