# The `metro-real` benchmark dataset

The synthetic seeder draws six straight corridors by hand. That is enough to test the
engine and too kind to benchmark it: a real route has hundreds of vertices, and real
trips are not spread evenly along an arterial. `metro-real` is built to be as close to a
real metropolitan workload as public data allows. **Nothing in it comes from a production
system.**

```bash
./scripts/dataset/build.sh       # Docker + Python 3.9+, a few minutes, ~1.5 GB in ./osrm-data
./mvnw test -Dtest=CorridorBenchmarkIT -Dbenchmark=true
```

The output goes to `dataset/` (git-ignored): 50,000 trips over about 21,000 distinct
routes, and 50,000 demands, in Sydney and Melbourne. The same seed gives the same bytes;
`manifest.json` records the checksums and every assumption below.

## What is measured data

| Input | Source | Used for |
|---|---|---|
| Residents per 400 m hexagon | [Kontur Population](https://data.humdata.org/dataset/kontur-population-dataset), CC BY 4.0 | Where people live: the home end of every trip and demand |
| Shops, offices, amenities, commercial buildings | OpenStreetMap, ODbL | Where people go: places counted per ~500 m cell |
| Road network | OpenStreetMap (BBBike city extracts), ODbL | Every trip is an OSRM driving route at full resolution, as the application stores it |

Cells with no road within 400 m (water, bushland, the edge of the extract) are dropped, so
demands and trips are drawn from the same places.

## What is assumed

No open dataset says who drives where and when at this resolution, so the rest is a model
with stated parameters (`ASSUMPTIONS` in `generate.py`):

* **Who goes where:** a gravity model. A destination is chosen in proportion to the places
  in its cell, discounted by `exp(-distance / β)`, with β = 14 km for commutes and 8 km for
  other trips. Trips under 2 km are discarded.
* **Who drives:** 60 % commuters, who publish the same home → work route on one to five
  weekdays and usually the way back; 40 % occasional drivers with a single trip. This is
  why 50,000 trips share about 21,000 routes.
* **When:** commutes around 07:30 and 17:15; other trips through the day, a little busier
  on Friday and Saturday.
* **Demand:** 70 % passengers (just over half of them commuting), 30 % parcels, most sent
  from a business to a home.
* **Capacity and detour radius:** the same distributions as the synthetic seeder, so the
  two datasets differ in geometry, space and time, and not in what vehicles carry.

Changing a parameter changes the numbers. The dataset is a reproducible stand-in for
production data and it is not a claim about any real marketplace.

## Licences

The generated files derive from OpenStreetMap, © OpenStreetMap contributors, under the
[ODbL](https://opendatacommons.org/licenses/odbl/), and from Kontur Population, CC BY 4.0.
They are not part of this repository and not covered by its Apache 2.0 licence.
