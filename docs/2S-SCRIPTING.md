# Making a two-stroke engine

An engine is a text file ending in `.2s`, plus one sound file.

## Quick start

1. Copy [template.2s](template.2s) and rename it, for example `rd125.2s`.
2. Record or cut one single firing from your engine and save it as a `.wav`.
3. Put its name on the `muffler` line.
4. In the app: **MENU → Import engine / sound files**, then select both files together.

## Writing rules

- One setting per line: the name, a space, then the value.
- `#` starts a comment.
- Anything you leave out keeps the RX100 value.
- Values that would break the simulation are pulled back into a safe range.

Every setting is listed, with notes, in the template.

## The sound file

- A PCM `.wav` (16, 24 or 32 bit, or float). Use 44.1 kHz. Only the first channel is used.
- Start it just before the bang and let it ring out. About a quarter of a second works well.
- One firing only. The app repeats it as the engine runs.
- If the file is missing, the RX100 sound is used only when you named `rx100_muffler.wav`.

## Tuning tips

| You want | Change |
|---|---|
| More top-end power | Open `exhaust_port` earlier (smaller number) |
| More low-end pull | Open `exhaust_port` later (bigger number) |
| Quicker revving | Lower `inertia` |
| A lumpier idle | Lower `idle_firing` |
| A bigger engine | Raise `bore` and `stroke`, then `inertia` and `mass` |
| Less booming at speed | Raise `ride_highpass` |

## Limits

One cylinder only, with piston ports and a reed valve. Twins and power valves are not supported.
