# TODO

- **Live telemetry through the relay**: stream low-latency live state (speed, battery, voltage, etc.) over the relay while the phone app is open, in addition to the queued record sync. Feasibility: the relay's bidirectional streams can carry it; needs a live frame type in `sync.proto` (or a separate service), a node-side publisher, and phone-side UI. **Status: not started.**
- **Live location**: show the scooter's current location live. Feasibility blocked on data: the node telemetry currently exposes no GPS latitude/longitude (only satellite counts), so the head unit would first need to expose Android location (LocationManager/permissions) as a telemetry field. **Status: feasibility to check.**
