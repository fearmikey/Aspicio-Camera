# Harness for the app's video stabilizer

Runs the path planner of the app's own video stabilizer (the engine behind Settings >
Video > Stabilization > Standard) on a desktop: the same Kotlin files the app ships, fed with simulated handheld pans whose truth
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
    tools/pan-harness/run.sh shake [x.stabilizer.gz]  # how much shake the crop takes; a clip's gyro as the hand
    tools/pan-harness/run.sh viewfinder [x.stabilizer.gz ...]   # the viewfinder's light steadying: shake left, how far it trails a pan
    python3 verdict.py x.stabilizer.gz [x.csv]        # what went wrong in a phone clip (csv: motion.py of its video)
    tools/pan-harness/run.sh clip x.stabilizer.gz x.csv   # a clip's test data from the phone
    python3 delay_sim.py sim photo.jpg ...           # handheld frames with a known gyro delay (random N: a random mix) ...
    cmake -S motion -B build/motion && cmake --build build/motion    # ... followed by the app's own PictureMotion.cpp:
    build/motion/picture_motion 320 180 < sim/NAME.gray > sim/NAME.motion   # (OpenCV 4 core + imgproc)
    tools/pan-harness/run.sh delaysim sim            # errors and refusals of the app's estimate
    tools/pan-harness/run.sh delayhand x.stabilizer.gz ...   # how often a real hand gives an answer
    python3 delay_sim.py gsim guided 36 photo.jpg ...        # whole guided sessions, then picture_motion as above and
    tools/pan-harness/run.sh guidedsim gsim
    tools/pan-harness/run.sh guided 100              # many guided sessions without pictures: hands, close subjects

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
(`AppStabilizerBudget`). At 5 a shaky upright phone is clearly worse; it isn't offered.

## What a phone clip taught (Pixel 10 Pro XL, 2026-12-22)

- The picture follows the plan; the main lens x zoom ratio is right to 1-2% on the telephoto. The camera
  doesn't report the active lens's crop, so that is what the app uses there (`FocalChoice`).
- Its gyro is stamped 2.6 ms late (95%: 2.4-2.8; +2.8 ms on the main lens, which has another exposure and
  readout time, so neither explains it). Fitted on one half of the clip and checked on the other, the
  leftover fell from 1.02 to about 0.42 px. `GyroClock` holds it for this model as a start
  until the phone has measured its own.
- 6.6 ms of the telephoto's readout went uncorrected: fast changes of speed leaned the picture. The rows now
  come from the lens in use (`LensView.withRowsOf`), on every phone.
- Hand at 10x: about 1.3 degrees per second above 3 Hz. Test data of phone clips isn't in this repository.

## When to leave it to the phone's stabilization (run.sh choice)

- Gyro delay not known: with the owner's hand at 10x, 5 ms leave 1.6 px and 10 ms 3 px with 1.4 jumps/s, as much
  as the phone's Standard; with a strong tremor (4.5 degrees/s) 5 ms already leave 7 px. Android's compatibility
  rules only recommend 100 ms or better. So phones that don't know their delay yet keep their own (`AppStabilizerPolicy`).
- Dim light: no limit. At 33 ms (the longest at 30 fps) and 10x the owner's clips blur the same as Strong's (dark grooves
  28-30 px wide in both) and jitter the same sideways (1.5 and 1.9 px against 1.7 and 1.8).
- Zoom: no limit. A clip keeps what it starts with, and the phone's stabilization is worst in clips that zoom in later.
  At 1x, walking (15 degrees/s per step) goes from 5.1 px to 0.2 px in the simulation, which has no parallax.

## Measuring the gyro's delay on the phone

`PictureMotion.cpp` follows 17 px blocks between frames of 320 px and fits one movement; blocks without detail in both
directions don't count, so stripes and walls give nothing. `GyroDelay` finds the delay at which the gyro explains that
movement, with free gain and axes as a check on the phone's description. `GuidedDelay` is the calibration
the user starts; `GyroDelayBook` weighs it against silent measurements from clips the app stabilizes.

Guided sessions, 100 per movement and distance (2026-12-23), whose hand also carries the phone along, sways, and whose
sensor sits up to 2 degrees turned:

| | finished | wrong by more than 1.5 ms |
|---|---|---|
| something across the room or farther, 10 ways of moving | 763 of 1000 (all "nearly still" and most "wild" fail) | 1 (1.56 ms) |
| something one or two meters away | 141 of 1000 | 31 (up to 4.9 ms) |

The measurements of a session agree within about 0.5 ms (median) in both rows: agreeing with each other proves little. That's why the
two directions are compared, the focus distance is checked where the phone knows it, the screen asks for something
far away, and a session counts as one witness that two clips can overrule. Rendered sessions: 24 of 24 good and dim ones
within 0.5 ms in 12 to 20 s; 12 of 12 with a person in the way or a steadied lens gave no answer.

Rendered frames with exposure blur, rolling shutter and noise, 5 s each (2026-12-23):

| | answered | error, ms |
|---|---|---|
| -30 to +60 ms at 0.5x, 1x, 2x and 10x | 32 of 32 | worst 0.4 |
| 240 random scenes (0.3-5 degrees/s, 15-30 fps, people walking, close subjects) | 104 | median 0.1, 95% 0.3, worst 0.5 |
| 80 random scenes steadied by optical or electronic stabilization | 0 | |
| wall, stripes, still hand, very fine grid at 10x, people filling 30-90% | 0 | |
| axes turned, mirrored or reversed | 0, recognized as such | |

The owner's clips (raw frames rebuilt from the stabilized video with its test data, so partly made with the same gyro):
2.4-2.7 ms in daylight, 2.9 and 3.2-3.5 ms in front of a TV, both dim clips of a paneled wall refused. Tolerance: 1 ms.
An error of 1 ms leaves about 0.6 px at 10x with his hand.

## Limits

- Phone clips replayed as camera motion already went through a stabilizer, so they aren't raw shake,
  and the replay has no gyro error. They show what the planner makes of real pans, nothing more.
- Simulated numbers have no motion blur, no rolling shutter and no measuring noise.
- Nothing here says how the phone's gyro clock, lens data or optical stabilization behave. That is
  what `clip` is for: it lines the gyro up with the recorded picture and prints the clock offset and
  focal length error.
