# Client API

Use JSON and a printable ASCII `Idempotency-Key` of 16–128 characters for every mutation. Keep the key and payload unchanged when retrying after a timeout. The same creation key produces the same entity ID and original creation response. Read current state with GET.

| Method | Path | Success | Example body or result |
|---|---|---|---|
| POST | /requests | 201 | `{"type":"WATER","location":{"latitude":14,"longitude":75.5},"details":"Drinking water"}` |
| GET | /requests/{id} | 200 | Status, generation, creation time, matching progress and assignment if finalized |
| PUT | /requests/{id}/status | 200 | `{"status":"COMPLETED"}` after assignment |
| POST | /resources | 201 | `{"type":"WATER","location":{"latitude":15,"longitude":76},"availability":true}` |
| GET | /resources | 200 | Global page with items and optional next |
| PUT | /resources/{id}/status | 200 | `{"status":"UNAVAILABLE"}` or AVAILABLE while unallocated |
| POST | /match/{id} | 200 | `{}` queues a new generation for unmatched work or resumes a paused intent without changing its identity |

Types are WATER, FOOD, SHELTER, MEDICINE and TRANSPORTATION. Latitude ranges from −90 to 90 and longitude from −180 to 180. Details require 1–2,000 Unicode code points with non-whitespace content. IDs contain 32 lowercase hexadecimal digits.

Invalid input returns 400, missing records 404, conflicting state or changed operation payload 409 and unavailable dependencies 503. A request can progress through PENDING, ASSIGNING, ASSIGNED and COMPLETED. UNMATCHED means no eligible supply through the 4,000 km policy limit. Matching can restart automatically when supply changes. Never use a new key to work around an uncertain write.

## Dashboard extensions

- `GET /resources?status=UNALLOCATED&sort=newest&limit=20` includes AVAILABLE and UNAVAILABLE. The default unfiltered API includes all states in ascending ID order. Filter by a single status or type. Newest sorts by descending registration timestamp then descending ID. Use `status=ALLOCATED&sort=allocated` for the latest 50 allocations. For either ordering, URL-encode the returned next value as after and keep the same filters. Limits are 1–100.
- `GET /resources/{id}` retains historical ownership. `GET /resources/{id}/candidates` gives up to five nearby same-type request suggestions or the finalized assigned request.
- `GET /map/locations?type=ALL` pages through request and resource markers. A single type is also accepted. `GET /web-config` returns tile URL and attribution. Geolocation is optional.
- `GET /requests/{id}/notifications` returns items and optional nextAfter. Pass nextAfter as after. `PUT /requests/{id}/notifications/{notificationId}/read` with `{}` preserves the first read time. This inbox is shared.
- `/health/live` reports process availability. On the API and coordinator `/health/ready` checks access to the three routed primary databases.

Coordinator requests except health require `X-Internal-Secret`. Operator scripts manage /internal/nodes, /internal/routes and typed /internal/data keys. Deleting an entity with permanent operation history is forbidden. Keep the coordinator and PostgreSQL ports private.
