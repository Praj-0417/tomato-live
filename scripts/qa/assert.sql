-- Run after load.py against the LOCAL database; every count must be 0.
SELECT 'orders with 2+ accepted offers' AS invariant, count(*) FROM
  (SELECT order_id FROM offers WHERE status = 'ACCEPTED' GROUP BY order_id HAVING count(*) > 1) d
UNION ALL SELECT 'orders assigned to 2+ riders in the timeline', count(*) FROM
  (SELECT order_id FROM order_events WHERE type = 'RIDER_ASSIGNED' GROUP BY order_id HAVING count(DISTINCT actor_id) > 1) d
UNION ALL SELECT 'riders over capacity (counter)', count(*) FROM riders WHERE active_orders > capacity
UNION ALL SELECT 'riders over capacity (real orders)', count(*) FROM riders r WHERE capacity <
  (SELECT count(*) FROM orders o WHERE o.rider_id = r.id AND o.status IN ('READY', 'PICKED_UP'))
UNION ALL SELECT 'capacity counter drift', count(*) FROM riders r WHERE active_orders <>
  (SELECT count(*) FROM orders o WHERE o.rider_id = r.id AND o.status IN ('READY', 'PICKED_UP'))
UNION ALL SELECT 'over capacity at any past moment', count(*) FROM
  (SELECT o.rider_id, o.assigned_at, r.capacity,
          (SELECT count(*) FROM orders x WHERE x.rider_id = o.rider_id AND x.assigned_at <= o.assigned_at
             AND coalesce(x.delivered_at, x.cancelled_at, 'infinity') > o.assigned_at) AS held
   FROM orders o JOIN riders r ON r.id = o.rider_id) h WHERE held > capacity
UNION ALL SELECT 'accepted offer and order disagree on the rider', count(*) FROM offers f JOIN orders o ON o.id = f.order_id
  WHERE f.status = 'ACCEPTED' AND f.rider_id IS DISTINCT FROM o.rider_id;
