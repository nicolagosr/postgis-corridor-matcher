-- =============================================================================
-- V2 — trip_reach: where each published trip can pick up or drop off, as boxes.
--
-- V1 finds the trips for a demand through a GiST index on the route, searched
-- with a constant 20 km box, because a per-trip radius cannot expand an index
-- search (ADR 002). On real routes that box covers most of a city: the index
-- returns thousands of polylines and nearly all are then discarded (ADR 005).
--
-- Here the radius moves to the other side. Each route is cut into pieces of at
-- most 128 edges, and each piece stores its bounding box already grown by the
-- trip's own detour radius. "Is this point inside the box?" is an index
-- condition, and it uses the real radius of every trip.
--
-- The boxes are a pre-filter and nothing else. They never decide a match: the
-- matching predicate runs unchanged on the trips they let through.
-- =============================================================================

-- The boxes of a route. Each one contains every point within radius_m of its
-- piece, measured as the engine measures it (on the spheroid), and also the
-- point of the piece that ST_LineLocatePoint would pick for such a point. Both
-- are needed: the first keeps the pre-filter lossless on distance, the second
-- on direction of travel. Hence the box is rounded outwards, three times:
--
--   * 110,000 m per degree is below the true figure everywhere, so a distance
--     in metres never becomes too few degrees;
--   * the same growth is applied to latitude and longitude, taken at the
--     latitude one degree further from the equator than the piece, because the
--     planar nearest point can be as far north as the geodesic one is east;
--   * 10 m plus a term in the square of the longest edge covers how far a
--     geodesic edge bows away from the straight line between its vertices
--     (millimetres on a road polyline, metres on a 20 km edge).
CREATE FUNCTION trip_reach_boxes(route GEOMETRY, radius_m INTEGER)
RETURNS TABLE (seq SMALLINT, reach BOX)
LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT p.piece::smallint,
           box(point(p.x_min - p.grow, p.y_min - p.grow),
               point(p.x_max + p.grow, p.y_max + p.grow))
      FROM (
        SELECT e.*,
               (radius_m + 10 + e.longest_edge_m ^ 2 * tan(radians(e.lat)) / (4 * 6371000.0))
                   / (110000.0 * cos(radians(e.lat))) AS grow
          FROM (
            SELECT (s.path[1] - 1) / 128                          AS piece,
                   min(ST_XMin(s.geom))                           AS x_min,
                   max(ST_XMax(s.geom))                           AS x_max,
                   min(ST_YMin(s.geom))                           AS y_min,
                   max(ST_YMax(s.geom))                           AS y_max,
                   max(111700.0 * sqrt((ST_XMax(s.geom) - ST_XMin(s.geom)) ^ 2
                                     + (ST_YMax(s.geom) - ST_YMin(s.geom)) ^ 2)) AS longest_edge_m,
                   least(89.0, greatest(abs(min(ST_YMin(s.geom))),
                                        abs(max(ST_YMax(s.geom)))) + 1) AS lat
              FROM ST_DumpSegments(route) s
             GROUP BY 1
          ) e
      ) p
$$;

CREATE TABLE trip_reach (
    trip_id             UUID NOT NULL REFERENCES trips (id) ON DELETE CASCADE,
    -- Position of the piece along the route. Pickup must not come after
    -- drop-off, so a trip whose first pickup box is after its last drop-off box
    -- is discarded before its polyline is read.
    seq                 SMALLINT NOT NULL,
    -- Copied from the trip so that the index can discard by time as well.
    departure_window    TSTZRANGE NOT NULL,
    -- Core PostgreSQL box, 32 bytes, in degrees of longitude and latitude.
    reach               BOX NOT NULL,
    PRIMARY KEY (trip_id, seq)
);

CREATE INDEX idx_trip_reach ON trip_reach USING GIST (reach, departure_window);
-- For the periodic purge of boxes whose window has ended (TripReachRetention).
CREATE INDEX idx_trip_reach_expiry ON trip_reach (upper(departure_window));

-- Only PUBLISHED trips can match, so only they have boxes: the table follows
-- the live offer, not the history. Maintained by the database for the same
-- reason as every other invariant here: a service that forgets to write the
-- boxes would make trips silently unfindable.
CREATE FUNCTION trips_maintain_reach() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        DELETE FROM trip_reach WHERE trip_id = NEW.id;
    END IF;
    IF NEW.status = 'PUBLISHED' THEN
        INSERT INTO trip_reach (trip_id, seq, departure_window, reach)
        SELECT NEW.id, b.seq, NEW.departure_window, b.reach
          FROM trip_reach_boxes(NEW.route_geom, NEW.detour_radius_m) b;
    END IF;
    RETURN NULL;
END
$$;

CREATE TRIGGER trips_reach_insert
    AFTER INSERT ON trips
    FOR EACH ROW EXECUTE FUNCTION trips_maintain_reach();

CREATE TRIGGER trips_reach_update
    AFTER UPDATE OF route_geom, detour_radius_m, departure_window, status ON trips
    FOR EACH ROW EXECUTE FUNCTION trips_maintain_reach();

INSERT INTO trip_reach (trip_id, seq, departure_window, reach)
SELECT t.id, b.seq, t.departure_window, b.reach
  FROM trips t
 CROSS JOIN LATERAL trip_reach_boxes(t.route_geom, t.detour_radius_m) b
 WHERE t.status = 'PUBLISHED';
