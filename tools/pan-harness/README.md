# Smooth pan harness

Runs the path planner of the app's own video stabilizer (Settings > Video > Stabilization > Smooth
pan) on a desktop: the same Kotlin files the app ships, fed with simulated handheld pans whose truth
is known, scored like the phone clips that started this (jitter around a straight line in 0.5 s
windows; one-frame speed changes over 12 px, 1920-wide video).

    tools/pan-harness/run.sh                         # all tables
    tools/pan-harness/run.sh a.csv b.csv             # plus phone clips replayed as camera motion
    tools/pan-harness/run.sh tune                    # sweep of the planner's settings
    tools/pan-harness/run.sh export path.csv         # one simulated pan ...
    python3 render.py path.csv stab stab.mp4         # ... drawn as a real video,
    python3 motion.py stab.mp4 stab.csv              # measured from its pixels
    python3 steady.py stab=stab.csv
    tools/pan-harness/run.sh trip                    # 10x -> 0.5x -> 10x: lens changes, wrong lens data, stalls
    tools/pan-harness/run.sh shake [x.smoothpan.gz]  # how much shake the crop takes; a clip's gyro as the hand
    python3 verdict.py x.smoothpan.gz [x.csv]        # what went wrong in a phone clip (csv: motion.py of its video)
    tools/pan-harness/run.sh clip x.smoothpan.gz x.csv   # a clip's test data from the phone

Needs a JDK 17+ and the Kotlin compiler Gradle brings along (run `./gradlew` once); the Python
scripts need OpenCV and NumPy, render.py also ffmpeg.

## The simulation

Pan speed varies by 15% (0.3-2 Hz). Shake is a sum of 60 sines per axis, 0.15-14 Hz, with a tremor
bump at 8 Hz, 1.2 degrees per second rms: a guess. The one clip recorded with (as far as known) optical
stabilization only still moves by the equivalent of 0.85 degrees per second at 10x, so raw shake is at
least that. The gyro runs at 200 Hz with noise, bias, a clock offset and a focal length error; optical
stabilization, when on, takes out a share of the shake above 0.5 Hz without the gyro knowing.

"All together" = gyro noise 0.015 deg/s/rtHz, bias 0.1 deg/s, clock off by 5 ms, focal length x0.95,
5% unseen lens movement, 0.6 px of lens play.

## Look-ahead and memory

15 frames of look-ahead need 141 MB at 1080p. With 10 (99 MB) or 8 (82 MB) the planner still has no
jumps and stays under Strong's jitter with nominal errors, so phones with less free memory use those
(`SmoothPanBudget`). At 5 a shaky upright phone is clearly worse; it isn't offered.

## What a phone clip taught (Pixel 10 Pro XL, Smooth pan, 2026-12-22)

- The picture follows the plan; the main lens x zoom ratio is right to 1-2% on the telephoto. The camera
  doesn't report the active lens's crop, so that is what the app uses there (`FocalChoice`).
- Its gyro is stamped 2.6 ms late (95%: 2.4-2.8; +2.8 ms on the main lens, which has another exposure and
  readout time, so neither explains it). Fitted on one half of the clip and checked on the other, the
  leftover fell from 1.02 to about 0.42 px. `GyroClock` holds it for this model only.
- 6.6 ms of the telephoto's readout went uncorrected: fast changes of speed leaned the picture. The rows now
  come from the lens in use (`LensView.withRowsOf`), on every phone.
- Hand at 10x: about 1.3 degrees per second above 3 Hz. Test data of phone clips isn't in this repository.

## Limits

- Phone clips replayed as camera motion already went through a stabilizer, so they aren't raw shake,
  and the replay has no gyro error. They show what the planner makes of real pans, nothing more.
- Simulated numbers have no motion blur, no rolling shutter and no measuring noise.
- Nothing here says how the phone's gyro clock, lens data or optical stabilization behave. That is
  what `clip` is for: it lines the gyro up with the recorded picture and prints the clock offset and
  focal length error.
