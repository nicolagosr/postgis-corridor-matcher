#!/usr/bin/env python3
"""Generates the "metro-real" benchmark dataset from public data only.

Nothing here comes from a production system. The inputs are:

  * Kontur Population (CC BY 4.0): residents per 400 m H3 hexagon. Where trips
    start in the morning.
  * OpenStreetMap (ODbL): shops, offices, amenities and commercial buildings,
    counted per ~500 m cell. A proxy for where people go, since no open
    workplace count exists at that resolution.
  * OSRM over the same OpenStreetMap extract: every trip is a real driving
    route, at full resolution, exactly as the application stores it.

Everything else is a stated assumption, kept in ASSUMPTIONS below so it is
written to the dataset's manifest: a gravity model for who goes where, a
commuting profile for when, and the capacity mix of the synthetic seeder.

Output (CSV, gzip): routes, trips (which reference a route, because a commuter
publishes the same route on several days) and demands. Times are minutes from
Monday 00:00 local time; the loader anchors them to a week in the future.

Standard library only. See scripts/dataset/build.sh for the whole pipeline.
"""

import argparse
import bisect
import csv
import gzip
import hashlib
import json
import math
import random
import sqlite3
import struct
import sys
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

# lon_min, lat_min, lon_max, lat_max. Inside the BBBike extracts of each city.
CITIES = {
    "sydney": (150.60, -34.10, 151.35, -33.55),
    "melbourne": (144.55, -38.10, 145.45, -37.55),
}

ASSUMPTIONS = {
    "gravity_beta_km": {"commute": 14.0, "other": 8.0},
    "min_trip_km": 2.0,
    "max_snap_m": 400,
    "driver_mix": {"commuter": 0.6, "occasional": 0.4},
    "commuter_days_per_week": {"1": 0.15, "2": 0.20, "3": 0.25, "4": 0.15, "5": 0.25},
    "commuter_return_share": 0.8,
    "occasional_return_share": 0.5,
    "am_peak": {"mean": "07:30", "sd_min": 50},
    "pm_peak": {"mean": "17:15", "sd_min": 60},
    "occasional_day_weights_mon_sun": [1.0, 1.0, 1.0, 1.0, 1.1, 1.3, 1.0],
    "trip_window_min": [30, 120],
    "detour_radius_m": [1000, 8000],
    "demand_mix": {"passenger": 0.7, "parcel": 0.3},
    "passenger_commute_share": 0.55,
    "passenger_window_min": [45, 180],
    "parcel_window_min": [120, 360],
    "parcel_from_business_share": 0.7,
}

DAY = 24 * 60
M_PER_DEG = 111_195.0


def distance_km(a, b):
    """Equirectangular; plenty for a destination-choice model inside one city."""
    lat = math.radians((a[1] + b[1]) / 2)
    dx = (a[0] - b[0]) * math.cos(lat)
    dy = a[1] - b[1]
    return math.hypot(dx, dy) * M_PER_DEG / 1000


def jitter(rng, point, radius_m):
    """A uniform point in a disc: people do not live on hexagon centroids."""
    r = radius_m * math.sqrt(rng.random())
    a = rng.random() * 2 * math.pi
    lat = point[1] + r * math.sin(a) / M_PER_DEG
    lon = point[0] + r * math.cos(a) / (M_PER_DEG * math.cos(math.radians(point[1])))
    return (round(lon, 6), round(lat, 6))


class Weighted:
    """Sampling proportional to weight, by bisection on the cumulative sum."""

    def __init__(self, items, weights):
        self.items = items
        self.cumulative = []
        total = 0.0
        for w in weights:
            total += w
            self.cumulative.append(total)
        self.total = total

    def sample(self, rng):
        return self.items[bisect.bisect_left(self.cumulative, rng.random() * self.total)]


# ---------------------------------------------------------------------------
# Inputs
# ---------------------------------------------------------------------------

def gpkg_centroid(blob):
    """Centroid of a GeoPackage polygon blob, as (x, y) in the layer's CRS."""
    flags = blob[3]
    envelope = (flags >> 1) & 0x07
    offset = 8 + {0: 0, 1: 32, 2: 48, 3: 48, 4: 64}[envelope]
    order = "<" if blob[offset] == 1 else ">"
    kind = struct.unpack_from(order + "I", blob, offset + 1)[0] & 0xFF
    offset += 5
    if kind == 6:  # MultiPolygon: use its first polygon
        offset += 4
        order = "<" if blob[offset] == 1 else ">"
        offset += 5
    offset += 4  # ring count; the outer ring comes first
    n = struct.unpack_from(order + "I", blob, offset)[0]
    xy = struct.unpack_from(order + "%dd" % (2 * n), blob, offset + 4)
    # The ring is closed, so the last vertex repeats the first.
    return sum(xy[0:2 * n - 2:2]) / (n - 1), sum(xy[1:2 * n - 2:2]) / (n - 1)


def mercator_to_lonlat(x, y):
    lon = x / 6378137.0 * 180 / math.pi
    lat = (2 * math.atan(math.exp(y / 6378137.0)) - math.pi / 2) * 180 / math.pi
    return lon, lat


def load_population(gpkg, bbox):
    db = sqlite3.connect(str(gpkg))
    table, column, srs = db.execute(
        "SELECT c.table_name, g.column_name, g.srs_id FROM gpkg_contents c "
        "JOIN gpkg_geometry_columns g USING (table_name) WHERE c.data_type = 'features'").fetchone()
    cells, weights = [], []
    for population, blob in db.execute('SELECT population, "%s" FROM "%s"' % (column, table)):
        x, y = gpkg_centroid(blob)
        lon, lat = mercator_to_lonlat(x, y) if srs == 3857 else (x, y)
        if bbox[0] <= lon <= bbox[2] and bbox[1] <= lat <= bbox[3] and population > 0:
            cells.append((lon, lat))
            weights.append(float(population))
    return Weighted(cells, weights)


def load_activity(csv_path, bbox, cell_deg=0.005):
    """Points of interest per ~500 m cell. One row of the CSV is 'lon,lat'."""
    counts = {}
    with open(csv_path, newline="") as f:
        for row in csv.reader(f):
            try:
                lon, lat = float(row[0]), float(row[1])
            except (ValueError, IndexError):
                continue
            if bbox[0] <= lon <= bbox[2] and bbox[1] <= lat <= bbox[3]:
                key = (int(lon / cell_deg), int(lat / cell_deg))
                counts[key] = counts.get(key, 0) + 1
    keys = sorted(counts)
    centres = [((k[0] + 0.5) * cell_deg, (k[1] - 0.5) * cell_deg) for k in keys]
    return Weighted(centres, [float(counts[k]) for k in keys])


# ---------------------------------------------------------------------------
# Model
# ---------------------------------------------------------------------------

def choose_destination(rng, origin, places, beta_km):
    """Gravity model: attraction x exp(-distance / beta), by rejection."""
    for _ in range(500):
        candidate = places.sample(rng)
        d = distance_km(origin, candidate)
        if d >= ASSUMPTIONS["min_trip_km"] and rng.random() < math.exp(-d / beta_km):
            return candidate
    return None


def clock(rng, mean_hhmm, sd_min, earliest=5 * 60, latest=23 * 60):
    h, m = mean_hhmm.split(":")
    return int(min(latest, max(earliest, rng.gauss(int(h) * 60 + int(m), sd_min))))


def off_peak(rng):
    mean, sd = rng.choices([("12:30", 150), ("18:30", 90), ("09:30", 60)], [0.5, 0.3, 0.2])[0]
    return clock(rng, mean, sd)


def weighted_day(rng):
    return rng.choices(range(7), ASSUMPTIONS["occasional_day_weights_mon_sun"])[0]


def capacity(rng):
    """Same mix as SyntheticCorridorSeeder, so the two datasets differ in
    geometry, space and time, and not in what the vehicles can carry."""
    seats = rng.randrange(5)
    parcels = rng.random() < 0.4
    if not parcels and seats == 0:
        seats = 1
    volume = 50 + rng.randrange(350) if parcels else ""
    weight = round(10 + rng.random() * 140, 2) if parcels else ""
    return seats, volume, weight, int(parcels and rng.random() < 0.3)


def plan_drivers(rng, city, homes, places, wanted_trips):
    """Drivers, each with the OD pairs to route and the trips to publish on them."""
    a = ASSUMPTIONS
    drivers, planned = [], 0
    while planned < wanted_trips:
        commuter = rng.random() < a["driver_mix"]["commuter"]
        home = jitter(rng, homes.sample(rng), 400)
        place = choose_destination(rng, home, places, a["gravity_beta_km"]["commute" if commuter else "other"])
        if place is None:
            continue
        place = jitter(rng, place, 250)
        radius = rng.randrange(*a["detour_radius_m"])
        seats, volume, weight, fragile = capacity(rng)
        trips = []  # (leg, minute of the week, window)
        if commuter:
            days = int(rng.choices(list(a["commuter_days_per_week"]),
                                   list(a["commuter_days_per_week"].values()))[0])
            leaves = clock(rng, a["am_peak"]["mean"], a["am_peak"]["sd_min"])
            returns = clock(rng, a["pm_peak"]["mean"], a["pm_peak"]["sd_min"])
            comes_back = rng.random() < a["commuter_return_share"]
            for day in sorted(rng.sample(range(5), days)):
                trips.append(("out", day * DAY + leaves + rng.randrange(-10, 11), rng.randrange(*a["trip_window_min"])))
                if comes_back:
                    trips.append(("back", day * DAY + returns + rng.randrange(-10, 11),
                                  rng.randrange(*a["trip_window_min"])))
        else:
            day, leaves = weighted_day(rng), off_peak(rng)
            trips.append(("out", day * DAY + leaves, rng.randrange(*a["trip_window_min"])))
            if rng.random() < a["occasional_return_share"]:
                trips.append(("back", day * DAY + min(leaves + rng.randrange(60, 300), DAY - 30),
                              rng.randrange(*a["trip_window_min"])))
        drivers.append({"city": city, "home": home, "place": place, "trips": trips,
                        "radius": radius, "seats": seats, "volume": volume, "weight": weight, "fragile": fragile})
        planned += len(trips)
    return drivers


def plan_demands(rng, city, homes, places, wanted):
    a = ASSUMPTIONS
    rows = []
    while len(rows) < wanted:
        home = jitter(rng, homes.sample(rng), 400)
        if rng.random() < a["demand_mix"]["passenger"]:
            commute = rng.random() < a["passenger_commute_share"]
            place = choose_destination(rng, home, places, a["gravity_beta_km"]["commute" if commute else "other"])
            if place is None:
                continue
            place = jitter(rng, place, 250)
            if commute:
                day, outbound = rng.randrange(5), rng.random() < 0.5
                peak = a["am_peak"] if outbound else a["pm_peak"]
                start = clock(rng, peak["mean"], peak["sd_min"]) - 20
            else:
                day, outbound, start = weighted_day(rng), rng.random() < 0.5, off_peak(rng)
            origin, destination = (home, place) if outbound else (place, home)
            seats = rng.choices([1, 2, 3], [0.75, 0.2, 0.05])[0]
            rows.append((city, "PASSENGER", origin, destination, day * DAY + start,
                         rng.randrange(*a["passenger_window_min"]), seats, "", "", ""))
        else:
            # A parcel goes to a home, from a business or from another home.
            if rng.random() < a["parcel_from_business_share"]:
                sender = choose_destination(rng, home, places, a["gravity_beta_km"]["other"])
                sender = sender and jitter(rng, sender, 250)
            else:
                sender = choose_destination(rng, home, homes, a["gravity_beta_km"]["other"])
                sender = sender and jitter(rng, sender, 400)
            if sender is None:
                continue
            start = clock(rng, "13:00", 180, earliest=8 * 60, latest=19 * 60)
            rows.append((city, "PARCEL", sender, home, weighted_day(rng) * DAY + start,
                         rng.randrange(*a["parcel_window_min"]), "",
                         5 + rng.randrange(75), round(1 + rng.random() * 29, 2), int(rng.random() < 0.2)))
    return rows


# ---------------------------------------------------------------------------
# Routing
# ---------------------------------------------------------------------------

def osrm_route(base_url, origin, destination):
    """(distance_m, duration_s, encoded polyline) or None when unroutable."""
    url = "%s/route/v1/driving/%.6f,%.6f;%.6f,%.6f?overview=full&geometries=polyline&steps=false" % (
        base_url, origin[0], origin[1], destination[0], destination[1])
    try:
        with urllib.request.urlopen(url, timeout=30) as response:
            body = json.load(response)
    except urllib.error.HTTPError:
        return None
    if body.get("code") != "Ok":
        return None
    if any(w["distance"] > ASSUMPTIONS["max_snap_m"] for w in body["waypoints"]):
        return None  # the point is not near a road: water, bushland, outside the extract
    route = body["routes"][0]
    if route["distance"] < ASSUMPTIONS["min_trip_km"] * 1000:
        return None
    return int(round(route["distance"])), int(round(route["duration"])), route["geometry"]


def near_a_road(base_url, point):
    url = "%s/nearest/v1/driving/%.6f,%.6f" % (base_url, point[0], point[1])
    try:
        with urllib.request.urlopen(url, timeout=30) as response:
            return json.load(response)["waypoints"][0]["distance"] <= ASSUMPTIONS["max_snap_m"]
    except (urllib.error.HTTPError, KeyError, IndexError):
        return False


def on_the_road_network(pool, base_url, weighted):
    """Drops the cells the extract has no road near: water, bushland, and the
    part of the bounding box the extract does not cover. Trips and demands are
    then drawn from the same cells, so no demand sits where no trip can go."""
    keep = list(pool.map(lambda cell: near_a_road(base_url, cell), weighted.items, chunksize=64))
    weights = [weighted.cumulative[0]] + [b - a for a, b in zip(weighted.cumulative, weighted.cumulative[1:])]
    return Weighted([c for c, k in zip(weighted.items, keep) if k], [w for w, k in zip(weights, keep) if k])


def route_driver(args):
    driver, base_url = args
    legs = {leg for leg, _, _ in driver["trips"]}
    routed = {}
    if "out" in legs:
        routed["out"] = osrm_route(base_url, driver["home"], driver["place"])
    if "back" in legs:  # routed on its own: one-way streets make it a different line
        routed["back"] = osrm_route(base_url, driver["place"], driver["home"])
    return routed


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--population", required=True, type=Path, help="Kontur Population GeoPackage")
    parser.add_argument("--activity", required=True, action="append", metavar="CITY=CSV")
    parser.add_argument("--osrm", required=True, action="append", metavar="CITY=URL")
    parser.add_argument("--trips", type=int, default=50_000)
    parser.add_argument("--demands", type=int, default=50_000)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--threads", type=int, default=8)
    args = parser.parse_args()

    activity = dict(a.split("=", 1) for a in args.activity)
    osrm = dict(o.split("=", 1) for o in args.osrm)
    rng = random.Random(args.seed)

    homes, places = {}, {}
    pool = ThreadPoolExecutor(args.threads)
    for city, bbox in CITIES.items():
        homes[city] = on_the_road_network(pool, osrm[city], load_population(args.population, bbox))
        places[city] = on_the_road_network(pool, osrm[city], load_activity(activity[city], bbox))
        print("%s: %d populated cells (%.0f residents), %d activity cells (%.0f places)" % (
            city, len(homes[city].items), homes[city].total, len(places[city].items), places[city].total),
            file=sys.stderr)
    residents = sum(h.total for h in homes.values())

    drivers, demands = [], []
    for city in CITIES:
        share = homes[city].total / residents
        # 8 % spare trips: some pairs turn out to be unroutable.
        drivers += plan_drivers(rng, city, homes[city], places[city], int(args.trips * share * 1.08))
        demands += plan_demands(rng, city, homes[city], places[city], round(args.demands * share))
    rng.shuffle(drivers)
    rng.shuffle(demands)
    demands = demands[:args.demands]

    routed = list(pool.map(route_driver, [(d, osrm[d["city"]]) for d in drivers], chunksize=64))
    pool.shutdown()

    args.out.mkdir(parents=True, exist_ok=True)
    routes, trips, dropped = [], [], 0
    for driver, legs in zip(drivers, routed):
        if any(route is None for route in legs.values()):
            dropped += 1
            continue
        ids = {}
        for leg, route in legs.items():
            routes.append((len(routes) + 1, driver["city"]) + route)
            ids[leg] = len(routes)
        for leg, minute, window in driver["trips"]:
            if len(trips) < args.trips:
                trips.append((ids[leg], minute, window, driver["radius"], driver["seats"],
                              driver["volume"], driver["weight"], driver["fragile"]))
    used = {t[0] for t in trips}
    routes = [r for r in routes if r[0] in used]
    if len(trips) < args.trips:
        sys.exit("only %d of %d trips could be routed" % (len(trips), args.trips))

    files = {
        "routes.csv.gz": (("id", "city", "distance_m", "duration_s", "polyline"), routes),
        "trips.csv.gz": (("route_id", "minute_of_week", "window_min", "detour_radius_m", "seats",
                          "parcel_volume_l", "parcel_weight_kg", "accepts_fragile"), trips),
        "demands.csv.gz": (("city", "type", "origin_lon", "origin_lat", "destination_lon", "destination_lat",
                            "minute_of_week", "window_min", "seats", "parcel_volume_l", "parcel_weight_kg",
                            "fragile"),
                           [(d[0], d[1], d[2][0], d[2][1], d[3][0], d[3][1]) + d[4:] for d in demands]),
    }
    manifest = {"seed": args.seed, "cities": CITIES, "assumptions": ASSUMPTIONS, "files": {},
                "drivers": len(drivers) - dropped, "drivers_dropped_unroutable": dropped,
                "cells": {city: {"residential": len(homes[city].items), "residents": round(homes[city].total),
                                 "activity": len(places[city].items), "places": round(places[city].total)}
                          for city in CITIES}}
    for name, (header, rows) in files.items():
        # mtime=0 and no file name in the header: the same input gives the same bytes.
        with open(args.out / name, "wb") as raw, gzip.GzipFile(fileobj=raw, mode="wb", mtime=0) as gz:
            text = "".join(",".join(str(v) for v in row) + "\n" for row in [header] + rows)
            gz.write(text.encode("ascii"))
        data = (args.out / name).read_bytes()
        manifest["files"][name] = {"rows": len(rows), "bytes": len(data),
                                   "sha256": hashlib.sha256(data).hexdigest()}
    (args.out / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(json.dumps({k: v for k, v in manifest.items() if k not in ("assumptions", "cities")}, indent=2),
          file=sys.stderr)


if __name__ == "__main__":
    main()
