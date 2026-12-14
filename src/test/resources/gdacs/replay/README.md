# GDACS approach replay

Run the following from the repository root with Docker available.

```powershell
.\mvnw.cmd test '-Dtest=GdacsHistoricalReplayTest,ForecastBacktestTest'
```

The replay runs offline after Maven dependencies and the PostGIS image are available. It seeds synthetic locations with enabled typhoon rules and no radius override in a disposable database. A JPA test slice calls the production geometry parser, bulletin verifier and PostGIS query. It checks that alerts, notifications and live observation tables stay empty. No scheduler or delivery worker is started.

## Results for the archived sample

The previous 24 h / 50 km default did not lead the first local signal in any of 24 warned cases. The widest setting found 17 early cases but missed four altogether. Phase 3 observes the 48 h / 300 km candidate with delivery disabled. These are storm/site pairs, not independent storms.

| Horizon | Radius | Early out of 24 | Late | No match | Early precision | Median lead |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 24 h | 50 km | 0 | 2 | 22 | 0% | — |
| 36 h | 200 km | 4 | 11 | 9 | 27% | 9 h |
| 48 h | 150 km | 5 | 8 | 11 | 38% | 9 h |
| 48 h | 200 km | 7 | 10 | 7 | 41% | 9 h |
| 48 h | 250 km | 12 | 8 | 4 | 60% | 12 h |
| 48 h | 300 km | 17 | 3 | 4 | 85% | 15 h |

These rows pool the two splits at zero delay. At 48 h / 300 km, 11 of 15 development cases and 6 of 9 holdout cases matched early. The holdout missed Guiuan, Tacloban and Cebu during Uwan. The three-hour delay reduced the pooled early count to 16 and median lead to 12 h. Some narrower settings gained matches because the rolling window extended three hours farther into the forecast. This is a sensitivity check, not a reason to delay ingestion.

The replay verified 34 of 44 requested episode pairs across ten storms. Ten requests lacked a usable pair due to retrieval errors, timeouts or incomplete responses. The manifest is a sample, not an inventory of every episode. No tested setting triggered on the 14 no-signal controls. That small group cannot establish a safe false-positive rate. Include more close passes, storms with no local warnings and more frequent forecast updates before calibration.

Of 114 exact-time comparisons with NOAA, 17 were at +24 h and 17 at +48 h. Median center errors were 58.7 km and 72.4 km respectively. These distances measure track error. They do not establish the extent of hazardous winds.

## How the worker uses the results

When the GDACS worker saves an eligible timed forecast, every enabled typhoon rule for an active user gets a 300 km advisory check over the next 48 hours. An explicit radius also enables a separate proximity check over the next 24 hours. Each uses the nearest verified segment clipped to its window. Both can match. A rule without a radius gets just the advisory check. Neither check controls official PAGASA warnings. The parser alone does not provide official warning delivery.

V23 stores forecast revisions and requires a closest approach time for each advisory or proximity observation. PostGIS estimates the fraction along the nearest segment and applies it to the segment duration, assuming constant speed. A stationary point uses the start of the interval. Live lead measures time until predicted closest approach. Replay lead measures time before a recorded signal. Neither predicts when hazardous conditions will begin.

Use this read-only query to inspect recent matches. Each forecast revision can produce a row per rule and kind. Count the first match per storm, site and kind when comparing against signals. Missing rows alone cannot distinguish a missed forecast from an ineligible rule or unavailable data.

```sql
SELECT e.disaster_event_id, e.gdacs_episode_id, o.alert_rule_id, o.observation_kind,
       o.forecast_source_url, o.forecast_issued_at, o.evaluated_at, o.window_end_at,
       o.distance_meters / 1000 AS distance_km, o.radius_meters / 1000 AS radius_km,
       o.closest_approach_at, o.lead_seconds / 3600 AS hours_to_approach
FROM gdacs_forecast_observation o
JOIN typhoon_episode e ON e.id = o.episode_id
JOIN gdacs_forecast_revision r ON r.episode_id = o.episode_id
    AND r.geometry_source_modified_at = o.geometry_source_modified_at
ORDER BY o.evaluated_at DESC
LIMIT 100;
```

## Reading the outputs

Open `target/gdacs-replay/summary.csv` and filter by split and delay. Each split has 24 combinations of 12, 24, 36 and 48 hours with 50 to 300 km in 50 km steps. The simulated evaluation instant is the bulletin time plus either zero or three hours. The horizon starts at evaluation, so delay also shifts the end of the window. Only the current snapshot's verified future segments enter that query.

- `decisions.csv` records the first qualifying episode and match time for each labeled storm and site. Later qualifying episodes count as repeated matches. They receive no additional credit. Actual delivery deduplication is outside this test.
- `coverage.csv` lists every selected episode, including unavailable inputs. Availability here describes retrieval for this sample only. Sparse snapshots can turn a real early match into an apparent late or missed match.
- `track-errors.csv` measures PostGIS geodesic distance in km between verified forecast endpoints and NOAA best-track centers at the exact same UTC time. Missing observations are omitted. No best-track positions or wind signals enter the matching query.

An **early** match precedes the first local wind signal. A tie or later match counts as **late**. A **miss** means no sampled match for a warned location. A **false positive** means a match at a documented no-signal site. The comparison measures advance notice of a wind signal, not all possible hazards. A no-signal location can still experience damaging rainfall.

- Early recall = early / (early + late + missed).
- Early precision = early / (early + late + false positives). This stricter measure penalizes late matches.
- Median lead is in hours for early matches only. Blank metrics have no denominator or no early matches.

## Evidence and limits

The [storm manifest](storms.json) links the source for each local label. Each warned site was selected from the first localities covered in that issuance. Times are UTC converted from Philippine time. For older cases the sources include contemporary reporting of PAGASA bulletins. Only sites marked `clear` are negative controls. Those labels use the highest-signal maps for Kristine and Uwan and the [Gorio summary](https://pubfiles.pagasa.dost.gov.ph/pagasaweb/files/tamss/weather/tcprelimsummary/PAGASA_Prelim_2025_GORIO_rev1.pdf#page=4) identifying just one affected province, Batanes. Phase 3 added Babuyan Claro in Cagayan for Gorio, plus Angeles, Malolos and Manila for both [Julian](https://pubfiles.pagasa.dost.gov.ph/pagasaweb/files/tamss/weather/tcprelimsummary/PAGASA_Prelim_2024_JULIAN_Rev.1.pdf#page=7) and [Marce](https://pubfiles.pagasa.dost.gov.ph/pagasaweb/files/tamss/weather/tcprelimsummary/PAGASA_Prelim_2024_MARCE_Rev.1.pdf#page=7) using the maximum signal extent in Figure 4. Only these no-signal sites are scored for the two added storms. A null firstSignal in those entries means no positive sites were sampled. Both storms had signals elsewhere. Other storm/site pairs are unscored. [Site coordinates](sites.json) are approximate test points in latitude, longitude order, not official locality boundaries.

The 2020–2024 development sample contains Rolly, Odette, Karding, Egay, Kristine, Pepito, Julian and Marce. Gorio and Uwan form a separate 2025 comparison. Both splits are shown for all settings. Reserve fresh storms for final validation if results here influence the choice of settings.

Each `eventId-episodeId.json` is a compact extract of two GDACS responses. For example, see the [Pepito report](https://www.gdacs.org/Cyclones/report.aspx?episodeid=24&eventid=1001124&eventtype=TC&sourceid=JTWC) and [episode geometry](https://www.gdacs.org/gdacsapi/api/polygons/getgeometry?eventtype=TC&eventid=1001124&episodeid=24). The extract retains report identity, selected source, timeline header, issue and forecast rows with times, coordinates and episode IDs, forecast lines and timed marker polygons. SHA-256 values identify the raw downloads. Archive modification dates validate the revision only. The extracts cannot establish exactly what GDACS published at an earlier instant or the delay before Tanaw received it. The zero-delay scenario is optimistic.

[NOAA IBTrACS v04r01](https://www.ncei.noaa.gov/data/international-best-track-archive-for-climate-stewardship-ibtracs/v04r01/access/csv/ibtracs.last3years.list.v04r01.csv) supplies the 2023–2025 reference positions in [best-tracks.json](best-tracks.json). The extract uses main-track ISO_TIME, LAT and LON for Doksuri (2023201N13134), Trami (2024293N13141), Man-yi (2024313N10169), Podul (2025218N19149) and Fung-wong (2025308N09145). The rolling CSV used here has SHA-256 `f9eb993e83414a95e5a4dcf37e4917233b3a426c046531271d27026f19e0d12b`.
