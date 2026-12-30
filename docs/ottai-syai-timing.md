# Ottai and Syai reading times

Glucy checks the record size. The same firmware can send 8-byte or
9-byte records. The glucose formula and 8-byte parser stay the same.

For 9-byte records, read bytes 4–6 (count from 0) in little-endian order.
Drop the two lowest bits. Add the remaining value in seconds to the
activation time. If that time is missing, estimate it from live readings.

- Record zero should come 60–119 seconds after activation. Otherwise,
  use the record number to calculate the time.
- If the clock is off by 30 seconds or more, use the expected time.
- A live reading cannot be later than its arrival.
- Keep saved times after an update. Count back from the next old reading
  to fill earlier gaps.

## Tests

One sensor showed a drop in delay from 81 to 19 seconds. We have not
tested V2.0 or V2.1 on a device.

All 243 records in `SyaiKitTests/Fixtures/v17_consolidated.bin` matched.
Record zero was 62 seconds after activation.

- SyaiKit (Nightscout Foundation, MIT) `9ba89259eb80fb3e6af9e300680df3858886d894`
- File SHA-256 `23ac7e537f1949df027826f7b5b1ed67924293f0390db72c76a81912fc2b76fe`
