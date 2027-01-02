# Changelog

All notable changes to this project will be documented in this file.

## [Unreleased]

### Added

- The app speaks 15 more languages: Arabic, Chinese (Simplified), Czech, Dutch, French, German, Hebrew, Italian, Persian, Polish, Portuguese, Russian, Spanish, Turkish and Urdu. It follows the phone's language, or the one you pick on the first page of the setup or under Settings > General > Language. Arabic, Hebrew, Persian and Urdu are laid out from right to left. The translations were drafted by AI and not yet checked by native speakers: Settings > About > Help translate shows how to improve them. The release notes stay in English. (#117)
- Page Scan: a Multi-shot mode for more detail than one photo can hold. Photograph the whole page first, then move closer and photograph its parts in any order. Each close-up is matched to the page, also across the folds of a leaflet, and merged into one larger scan (up to 50 MP, less on phones with little memory), and a small map shows which parts are covered. A close-up that can't be placed, is blurred or isn't closer than the first photo is refused with a hint, and the others are kept. Single, one photo as before, stays the default.
- Torch, a new flash choice in Photo, Portrait and Page Scan: the rear light stays on in the viewfinder and while the photo is taken, and the flash itself doesn't fire. It is the last choice of the flash button and is also in the settings sheet, on phones whose rear camera has a light. HDR pauses while it is on, as it does with the flash. In Video, Slow motion and Time lapse it counts as On. It ends when you leave the app, so opening the camera never turns the light on, and the flash setting you used before is back. (#106)
- Focus light (Settings > Photo): in the dark, the rear light helps when you tap or long-press to focus, and goes off again before the photo. Choose Off (the default), With flash (when the flash is set to Auto flash or On) or Always. Exposure and white balance are then measured again without the light, so a photo taken right after focusing waits for that, 2 seconds at most. In Photo and Portrait, on phones whose rear camera has a light. The light never comes on by itself. (#108)
- Motion photo (Settings > Photo, off by default): Photo mode pictures also carry a clip of about 3 seconds from around the shutter, in the format Google Photos and other gallery apps play. Each one is a single JPEG that opens as a normal photo everywhere. Sound is a switch of its own, also off: the microphone then runs the whole time Photo mode is open. HDR, RAW + JPEG, Night, burst and Zoom Enhance photos are saved without a clip. (#120)
- Palm timer: a sheet with a short animation shows how it works, the first time you open the front camera with it turned on.

### Improved

- All text in the app now comes from resource files, so it can be translated. Counts are written correctly too ("1 frame" instead of "1 frames"). Nothing else looks different. (#117)
- Video: with Stabilization "Standard", the viewfinder is now steadied a little too when the app's own stabilizer records (1080p at 30 fps). It takes out quick shake and still follows your movements. The picture isn't cropped any more than before, and the saved video doesn't change.
- Timer: the shutter shows a stop square while the timer counts down, as a tap on it cancels the timer.
- Square (1:1): the viewfinder sits in the middle, where the 4:3 one is, instead of right under the top bar.

### Removed

- Record audio (Settings > Video). Videos now always have sound while the app may use the microphone, also if you had turned the switch off. For silent videos, turn off the microphone permission in Android's app settings.

### Fixed

- Timer: switching to Video or Panorama during the countdown cancels it. It went on, and then the photo failed or a panorama started by itself.
- Video, Slow motion and Time lapse: the light comes back on when you return to the app with the flash set to On. It stayed off while the button showed it as on.
- Timer light: canceling the timer during a blink no longer leaves the light on.
- Fairphone 6 and 6+: videos are recorded with both microphones. Only the top one was used, so the sound was thin and quiet. (#126)
- Tap to focus: when nothing sharp is found, continuous autofocus takes over again, as it was meant to. The lens stayed where the search gave up until the next tap or until you turned the camera away.

## [1.8.0] - 2026-12-30

### Added

- AV1 (Settings > Video > Video format): an open, royalty-free format with smaller files than H.265, on phones with Android 14 or newer and AV1 encoder hardware. Where the phone can't record AV1 at the chosen size or frame rate, it records H.265 instead. HDR videos stay H.265.
- Audio format (Settings > Video): record the sound as Opus, an open, royalty-free format, instead of AAC. AAC stays the default, because more players and editors open it. Extra lenses that are separate cameras always record AAC.
- Save folder (Settings > General): Portrait, Night, Slow motion, Time lapse, Video, Panorama, Long exposure and Page Scan can each have a folder of their own. Until you choose one, they go to the default folder as before. The setting is now a screen of its own instead of a popup, and offers the folders you already use. Files you already have are not moved, and Astro keeps saving to DCIM/Astro.
- Mic level: a slider (Video settings > More, and Settings > Video) records videos up to 20 dB louder, for phones whose microphone is too quiet, or up to 15 dB quieter. At 0 dB, the default, the sound stays exactly as the microphone delivers it. A boost can't distort loud sounds: a limiter turns them down in time. It also applies to videos taken by holding the shutter, but not to extra lenses that are separate cameras, where the slider is off.
- Microphone (Settings > Video): videos can be recorded with an external mic, on every lens. Automatic, the default, uses a USB or wired mic while one is plugged in. A Bluetooth mic or headset is used when you choose Bluetooth; it takes about a second to connect as a recording starts, and the phone's mic fills in until then. Phone always uses the phone's own microphones.
- While recording, a small note below the time says when the sound is too loud: "Mic level too high" when the boost has to be held back all the time, or "Sound too loud for the mic" when the microphone itself can't take it (that one also without a boost).
- Save to (Settings > General, while an SD card is in the phone): keep new photos and videos on the SD card, in the same folders as on the phone, Astro's too. If the card is missing, read-only, nearly full (under 100 MB free) or fails, new files go to the phone and a message says so. A video stops, and is saved, before the card is full; on a FAT32 card also just before 4 GB, the most such a card takes in one file. A video is lost if the card is taken out while it records.
- Square photos: Ratio in the camera's settings has a fourth choice, Square (1:1). The viewfinder turns square and photos are saved as you see them, cut from the middle of the 4:3 picture (12 MP becomes about 9 MP). The RAW file of RAW + JPEG keeps the whole picture, videos stay 16:9, and Page Scan, Panorama and Astro keep their own shape.

### Changed

- Record audio is no longer in the Video settings sheet. It is still in Settings > Video.
- Video, Slow motion and Time lapse always show a 16:9 viewfinder, the shape of the video, so it shows what is recorded and no longer changes when a recording starts. The 4:3 setting now applies to the photo modes only; Full screen stays full screen.
- The Scan mode is now called Page Scan, so it isn't mistaken for the QR code scanner.
- Page Scan finds pages better: a hard shadow across the page or a turned page no longer pulls a corner away, smaller pages (from about 4% of the picture) are found, and dark things such as a black keyboard are no longer taken for a page. When it isn't sure about the outline, it opens the corner editor so you can check it before the page is flattened.
- The setup now asks for notifications together with the camera and microphone (Android 13 and up), so the quiet What's new notification after an update is on unless you decline. If you have already done the setup, turn it on in Settings > Advanced > What's new notifications.

### Fixed

- Slow motion: the viewfinder no longer freezes for several seconds after a recording is stopped (seen on a Pixel 10 Pro XL).
- Video at 60 fps really records 60 fps on phones whose camera does that only with a 16:9 viewfinder, such as the Pixel 10 Pro XL. It recorded 30 there.
- Video at 60 fps: the video encoder is now set up for 60 fps. It was set up for 30, so each frame got about half the data it should have. Files at 60 fps get larger. Phones whose camera can't take photos during a recording at that rate keep the old setup.
- Frame rate: 60 fps can only be chosen where the camera offers it at the chosen resolution. Before, the app let you pick it and recorded at 30 without saying so. (#76)
- Video resolution: 4K can only be chosen on a camera that records it. On others, such as the Pixel 10 Pro XL's front camera, the app showed 4K and recorded 1080p without saying so. It now shows 1080p there and offers 60 fps if the camera has it at that size. The 4K setting stays for the other cameras.
- Fairphone (Gen. 6) and 6+: 60 fps at 1080p on the main and front camera. The phone doesn't list it, so the app never asked for it. (#76)
- Astro sessions longer than a few seconds no longer stop on their own and hang at "Saving". The check that restarts a stuck viewfinder took the camera away from them.

### Improved

- Photos always use the lens's optical stabilization where it has one, and never electronic stabilization, which is meant for video. Until now plain, Portrait, HDR and RAW photos left the choice to the phone. Video stabilization is unchanged.
- Notifications, calls and alarms no longer make a sound or vibrate while you record a video or take a photo, so they can't end up in the video or shake the shot. They still arrive, and everything is back to normal right after. Astro and Time lapse, which can run for hours, only stop the vibration, so an alarm still rings.

## [1.7.0] - 2026-12-29

### Added

- Burst: in Photo mode, press the shutter and slide left to take photos until you let go, up to 50. They are plain photos, without flash, HDR, Night or Zoom Enhance, saved as BURST_ files.
- Save folder (Settings > General): choose where new photos and videos are saved: DCIM/Camera (as before, and still the default), Pictures/Aspicio, or a folder name of your own in DCIM or Pictures. Photos and videos you already have are not moved, and Astro keeps saving to DCIM/Astro. Folders on an SD card can't be chosen.

## [1.6.0] - 2026-12-28

### Added

- Night and Portrait photos now say in the file what kind of photo they are, in the way Google Photos reads. Google Photos then shows a moon on Night photos (checked on a Pixel). It takes the icon from the phone's own camera app, so other phones may show none.

### Improved

- Editable blur (Settings > Photo, called Save depth for other apps before) is now on by default: Portrait photos also carry the photo without blur and a depth map, so you can change or remove the blur later, for example in Google Photos under Edit > Tools > Blur. Portrait files get about twice as big; if you had turned it off yourself, it stays off. With Underwater on, phones whose photos are color-corrected after saving keep the correction and leave out the editable blur.
- Night photos are clearer in the dark, most of all zoomed in: shadows are no longer cut off to black, the frames line up much better in low light and when your hand turns a little between them (fine detail used to smear away, most of all toward the corners), each frame collects more light, noise is reduced while clean photos stay as they are, and very dark scenes come out brighter. A small lit part in a black room (sunlight at a curtain's edge) is now merged from all frames instead of one or two, comes out bright and smooth, and the black around it stays black. Lit rooms look closer to what you see instead of washed out. Night and Long exposure photos now also record their exposure time and ISO.
- Night photos need much less holding still: about 1 second in a dim room and never more than about 3.3 seconds in the dark, from the touch on (it was 5 and up to 9 seconds). The camera starts from what the viewfinder has already measured instead of measuring everything again, the frames no longer wait for each other to be combined, and "Processing" starts as soon as the last one is taken: you can put the phone down then. A slow phone takes fewer frames rather than longer. Combining the frames is faster, too. In very dark scenes the faintest detail can be a little weaker than with a longer hold.
- Night and Astro: the viewfinder is brighter in the dark, so you can see what you are aiming at. Phones that offer Android 15's low-light boost get the most out of it; on others the viewfinder runs a little slower to collect more light.
- Night in near darkness, most of all at 10x: when the scene turns out darker than the viewfinder said, the photo gets the longer hold that such a dark scene is meant to have (still at most about 3.3 seconds). A 10x photo had collected only a tenth of a second of light.
- Night: the area around a small lit part of a black, very noisy picture is no longer brightened into colored specks.
- Night: edges such as picture frames and door frames are smooth instead of ragged and speckled, and photos with enough light keep more fine detail because the camera's own noise reduction is off for them.
- Night zoomed in: the white balance is no longer kept from the first moments after the phone changes lenses.
- Night photos are as bright as Pixel Camera's of the same scene, at every zoom: less washed out at 1x in lit rooms, and brighter zoomed in. The exposure slider now works on top of that.
- Night: black stays black instead of gray in brighter rooms.
- Night outdoors at dusk: bright parts such as a white house are no longer too dark and shadows stay deep.
- Night zoomed in past a telephoto (5x and up on most phones): the photo is taken with the same lens the viewfinder shows. In the dark the phone uses its main camera there, but the photo switched to the telephoto with the main camera's colors and focus, and came out orange and blurry.
- Night photos of dim rooms are no longer hazy: they keep deep shadows and firm contrast instead of being lifted to a pale gray, and plain walls come out smooth instead of blotchy.
- Updated the camera library (CameraX 1.5.3 to 1.7.0). It has a new camera engine and writes video files in a way that keeps a recording playable if the app is closed in the middle of it.
- Video: the viewfinder uses a smaller picture than the recording, and stabilization and frame rate are set before the camera starts, so the phone has less to do while recording. The video itself keeps its full size.
- Videos are now saved as H.265 (HEVC) by default, also without HDR video: about 40% smaller files at the same quality. Phones without H.265 hardware keep recording H.264. If you chose a format in Settings > Video > Video format before, that choice stays; pick H.264 there if an older player or editor can't open your videos.

### Fixed

- QR codes that the scanner never recognized, such as some printed on bottles and light ones on a dark background, are read now (with the ZXing library, on the device).
- QR codes and barcodes are read much sooner, above all small ones and those held far away: the scanner looks at every detail of the picture and at an enlarged view of its middle, and no longer waits for the palm timer.
- The scanner no longer suggests barcodes that aren't there, read once from a texture such as a steering wheel's grip. A product barcode now has to be read twice.
- White face boxes no longer appear on doorways, lamps, steering wheels and other things that aren't faces. The camera's own face detection reports those, so a face now has to be confirmed by a small face detection network (YuNet, on the device) before it is marked. The palm timer and Portrait use it too, instead of Android's old detector.
- On devices with only one camera, the switch-camera button is gone; tapping it left a frozen, blurred picture. A device with only a front camera now opens that one. If the missing camera turns up later, restart the app to get the button back.
- Night: pressing stop early now uses every frame that was already taken, instead of only those that had been combined.
- Night: a photo of a dark room is no longer blurred all over because the lens went back to something near the viewfinder had focused on earlier.
- Night: when the camera has to focus again for the photo, the lens now stays exactly where autofocus put it. Before, it was sent to the distance that was read, which could still be changing.
- Night after zooming to another lens: the photo no longer takes over the white balance of the lens before.
- Auto Night no longer stays on in a room that is light enough for an ordinary, instant photo. After zooming in on something dark and back out it could keep the moon on the shutter, and the next photo took seconds. It now judges the light again after every zoom and switches off sooner when it gets lighter. Night mode itself always takes a Night photo, as before.
- Night and Long exposure: opening another camera app before the photo is finished no longer loses it. It is made from the pictures taken so far; before, the screen could stay on "Hold still" for up to 30 seconds and the photo was gone.
- Night, Long exposure and Zoom Enhance burst photos had too much contrast: the darkest tones turned black and the brightest white. They now keep the brightness the camera recorded.
- Night: the viewfinder no longer goes black or shows grainy frames while a photo is taken. The picture stays up from the moment you press the shutter and gets cleaner as the frames are combined. The countdown starts the moment you touch the shutter, covers the whole time you have to hold still (also while the camera opens and measures the light) and runs evenly to the end; it learns how long your phone takes from your last Night photos. The dot in the middle only starts to follow your movement once the camera is really taking the photo, so it no longer drifts off before that.

## [1.5.0] - 2026-12-24

### Added

- Calibrate stabilization (Settings > Video, and an optional page at the end of the setup): point the phone at something detailed and well lit, tilt it gently for about 15 seconds, and "Standard" can use the app's own stabilizer for steadier videos when you pan or zoom in far. It only appears on phones that can benefit, and nothing changes if you skip it or it can't measure. The pictures it compares with the motion sensor stay in memory and are gone after a moment.
- What's new notification: the first time the app opens after an update, one quiet notification (no sound, no popup) lists what changed in that version, so the camera is never held up by a dialog. Tapping it shows the release notes in the app; Settings > About > What's new shows them too. It needs Android 13's notification permission, which is optional: the setup's permissions page asks for it on new installs, and Settings > Advanced > What's new notifications (on by default) asks when it is turned on. Without the permission nothing is shown and the camera never asks.

### Changed

- The app checks how much memory the phone has and adjusts. With about 4 GB, HDR photos are merged at 4 MP and Portrait's viewfinder shows a simpler blur (photos still blur by distance). With about 3 GB or less, HDR is turned off and Portrait blurs evenly. Settings and the setup's test page say so. Phones with 6 GB or more keep everything, and your settings are not changed.
- Portrait gives its memory back after you leave the mode (several hundred MB): right away with 4 GB or less, after 30 seconds with 6 or 8 GB, and after 10 minutes with 12 GB or more, so switching back and forth stays quick. It is freed earlier when you leave the app or memory runs short.
- Stabilization "Standard" can now use the app's own stabilizer, which follows a pan at an even speed when you are zoomed in far, where the camera's holds the picture and then leaps after you, and stays steady when you zoom out and back in. The app picks the better one before each recording: its own for 1080p up to 30 fps with the back camera, without HDR, on phones that are fast enough, have the memory and whose motion sensor timing is known (built in for the Pixel 10 Pro XL, measured with Calibrate stabilization on others). Otherwise the camera's stabilization works as before. With its own, the viewfinder is cropped to what is recorded (12% less in width and height) but not steadied, so it can look shakier than the video.
- Zooming while recording is smoother: zoom presets and the volume keys glide at an even speed with soft starts and stops (10x to .5x takes just under 2 seconds instead of 0.4), changing your mind mid-zoom carries on from there, and pinching is lightly smoothed. In a hurry? Tap the same zoom button again. The zoom runs independently of the screen, so a busy screen no longer makes it hitch. The switch from one lens to another can still show. Outside recording the zoom is as fast as before.
- Stabilization "Standard" switches to Strong for recordings that start zoomed in to about 7x or more (1080p at 30 fps, on cameras that offer it), which was steadier in slow pans at 10x. It switches before you record and stays for the whole clip, also when you zoom out. The viewfinder can look shakier than the video. Off and Strong stay as chosen.
- Stabilization "Off" now also turns the lens's optical stabilization off, where the camera allows it.

### Fixed

- Videos could lose much of their sound before the end on slow or busy phones. The sound no longer waits for the screen while recording. Applies to Video mode and to videos recorded by holding the shutter.
- A shot is no longer lost, and the app no longer closes, when memory runs out during an HDR, 12 MP or Portrait photo. The app then saves a simpler version, at worst the photo as the camera delivered it.
- Soft, smeared photos at 10x with Zoom Enhance on. On phones with a high-resolution 5x telephoto (such as Pixel Pros), 10x is sharp without upscaling, but the app could take the lens for an ordinary one and save a merged low-resolution burst instead, also as the original. 10x is now a normal full-size photo there, and Zoom Enhance starts further in.
- With Zoom Enhance on, the original photo is always the camera's own full-size shot now, never the merged burst.
- Zoom Enhance no longer smears the background when something large moves in the picture or the hand turns a little between frames, and it keeps the detail the photo already has instead of redrawing it.
- A far zoom shot is no longer lost when memory runs out while it is finished: the photo is then saved as the camera delivered it.
- Switching modes or changing the video resolution twice in quick succession, or a very short hold-to-record in Photo, could leave the viewfinder frozen, and recordings saved nothing until you left the app and came back. The camera now starts cleanly in that case. If the viewfinder still freezes, the app restarts the camera by itself after a few seconds, never during a recording.
- When a recording saves nothing because the camera sent no picture, the message now says so instead of "Video too short".

## [1.4.0] - 2026-12-18

### Added

- HDR video (Settings > Video > HDR video, off by default): Video mode records 10-bit HDR (HLG, saved as H.265) on cameras that support it, for brighter highlights on HDR screens. Other cameras keep recording normal video.
- Video format (Settings > Video > Video format): H.264 (default) or H.265 (HEVC) for smaller files. Slow motion, time lapse and extra lenses recorded through Camera2 use HEVC when the phone has an encoder for it; Video mode uses it with HDR video on.
- Optimize FPS (Settings > Video, off by default): with Frame rate at 60 fps, Video drops to 30 fps in low light for brighter, cleaner video and goes back to 60 when there is light again.
- Audio zoom (Settings > Video, off by default): focuses the microphones on what you zoom into, on phones that support it. For now it only works on extra lenses that record through Camera2.
- Ultra HDR photos (Settings > Photo > Ultra HDR, on by default where the camera offers it, Android 14+): Photo mode saves JPEGs with a gain map, so HDR screens show brighter highlights while other screens and apps show the normal photo. 12 MP, full-resolution, zoomed-in and Zoom Enhance photos keep it; HDR, Night, Portrait and RAW photos stay standard JPEGs.
- Rich color (Settings > Photo > Rich color, off by default, Android 14+ cameras that offer Display P3): HDR, Night, Long exposure and RAW + JPEG photos are captured and saved in Display P3 for more vivid colors on wide-color screens. Regular photos stay sRGB.
- Save depth for other apps (Settings > Photo, off by default): Portrait photos also carry their depth map and the photo without blur, in Android's Dynamic Depth format, so gallery apps that read depth photos can change the blur afterwards. Portrait files get about twice as big; other apps still show the blurred photo as before.
- Underwater (Settings > Advanced, off by default): restores the reds and greens water takes out, for a phone in a waterproof case or housing. On phones whose camera lets the app set its colors, it applies to the viewfinder, photos and video; on other phones photos are corrected after they are saved, the viewfinder shows an approximation and video stays as shot.

### Changed

- The palm timer now finds hands with a small on-device hand detection network (MediaPipe's palm detector) instead of a skin-color guess, so it reacts much more reliably when you hold up an open hand, also without your face in view, in mixed light and from farther away. Hold the open hand up, fingers up and palm toward the camera, for about half a second. A second small network (MediaPipe's hand landmark model) then checks the finger joints, so peace signs, crossed fingers, a pointing finger, a thumbs-up or the back of the hand don't start it, and more open hands are recognized.
- Face, hand and QR code boxes on the viewfinder now follow what they track almost at once instead of trailing behind it, and have a new look: thin rounded corner brackets with a soft shadow that fade in and out instead of popping. Where the phone's camera detects faces itself, face boxes in Portrait and for the palm timer move with every frame of the viewfinder and frame the whole face. The palm timer's boxes also line up with the picture in the 16:9 and full-screen formats.
- The palm timer follows a raised hand much faster: once it has found a hand it tracks it frame by frame with the finger-joint network instead of searching the whole picture again, and on phones whose camera detects faces it uses those faces instead of its own slower face search. The hand box now hugs the hand.
- The default app icon is now Original (blue). If you never picked an icon, yours changes on update (some launchers drop the home-screen shortcut, add it again from the app drawer); an icon picked in Settings > Appearance > App icon is kept.

## [1.3.0] - 2026-12-15

### Added

- A new app icon (an aperture whose blades leave an A-shaped opening) in eight colors to choose from in Settings > Appearance > App icon. The new icon is applied once you leave the app.

### Fixed

- Video on an extra rear lens (phones where the ultra wide or telephoto is its own camera) now records at 60 fps when Frame rate is set to 60 fps and the lens can do it at the chosen resolution; otherwise it keeps the resolution and records a steady 30 fps.

### Improved

- Video stabilization is now Off, Standard or Strong (Settings > Video > Stabilization, or the quick settings). Standard, the new default, follows your movements more naturally and the viewfinder shows the same steadied picture you record; phones without it use Strong, the previous behavior. Time lapse now follows the setting too.
- Video recording works on Android 17 phones whose camera reports the new HDR video formats: the camera library update fixes a start-up failure there (seen on the Android 17 emulator, where video could not be recorded at all).
- Video: with Frame rate on Auto the viewfinder and recording now run at a steady 30 fps instead of dropping toward 15-24 fps indoors.
- Video: photos taken while recording are saved at the video's size, which keeps the camera lighter while it records; 60 fps is only used when the camera can really record at 60 at the chosen resolution (otherwise 30).

## [1.2.10] - 2026-12-09

### Added
- Astro mode (between Night and Panorama): a tripod interval shooter for star trails. Manual exposures up to the sensor's longest shutter speed, focus locked at infinity, Kelvin white balance from the sensor's own calibration, 1 to 1000 frames (or until stopped) with an optional gap, optional RAW + JPEG, saved to DCIM/Astro. A running session shows a dim red screen with the frames saved, time left and free storage. Adapted from @theogatsios's fork, thanks @theogatsios.
- Scan mode (after Panorama) for documents: a live outline of the page in the viewfinder, perspective correction with a corner editor and magnifier, and four looks (Auto removes shadows and tint, Grayscale, B&W, Original). Nothing is saved until you tap Save. Adapted from @theogatsios's fork, thanks @theogatsios.
- Lens switching for phones that list an ultra wide or telephoto as a separate camera the default one can't reach (some Xiaomi, Poco, Motorola and older Samsung phones), including video on those lenses. Nothing changes on Pixels and current Samsungs. Adapted from @theogatsios's fork, thanks @theogatsios.
- Photo zooms past the camera's own limit up to 100x (a 30x camera reaches 100x, a 10x camera 33x) with pinch or the volume keys, by cropping the viewfinder and the photo.
- Zoom Enhance takes a short burst far past a lens and merges it before upscaling, like Pixel's Super Res Zoom: the saved photo has more real detail even without the AI copy.
- First-launch setup: asks for the permissions (only the camera is required), shows which camera the power button's double press opens and helps make it this one, and tests the phone so Zoom Enhance is only offered where it runs fast enough. Existing installs see it once after updating; Settings > Advanced > Run setup again shows it again.

### Improved
- Zoom Enhance is faster and looks less painted: it uses the phone's GPU or NPU when one gives the same picture faster (it checks on the first enhanced photo and falls back to the CPU), uses lighter noise reduction by default, and no longer draws dark rims around edges.
- The zoom row ends at twice the longest lens (for example .5 / 1x / 2x / 5x / 10x on a Pixel Pro) instead of at the top of the zoom range; pinch still goes all the way.
- HDR merges faster (exposure fusion on a quarter-size base with full-size detail). Adapted from @theogatsios's fork, thanks @theogatsios.
- Portrait's live blur without a face keeps the same subject from one depth estimate to the next instead of jumping between two similar candidates (a mug and a lamp behind it), a shaking hand no longer makes it drop the subject, and it comes back when you point at the subject again.
- The zoom labels, the photo/video toggle and the manual-control icons turn in landscape, and icons take the short way round.

### Fixed
- HDR photos no longer hang on "merging" and fail on Qualcomm CamX phones (for example a Redmi Note 13 Pro 5G on LineageOS) (#1, thanks @theogatsios for the diagnosis and fixes).
- Double-pressing the power button on a locked phone opens the camera again instead of only lighting up the screen.
- The viewfinder no longer stays black after coming back from the gallery.
- Portrait's live blur no longer trails behind and smears across the screen when the camera moves slowly with no face in view.
- The zoom resets after leaving the app, so the zoom row no longer shows an old zoom while the camera is at 1x.
- The README explains which APK to download (#30, thanks @KXPN).

## [1.2.9] - 2026-12-07

### Added
- The app is now called Aspicio Camera. The launcher icon still says Camera, and the app ID is unchanged, so it updates in place. The source code moved to https://github.com/fearmikey/Aspicio-Camera (old links redirect).
- Zoom Enhance (optional, Photo settings): photos taken at 2x or more past a lens (for example 4x on the main camera) also get an AI-upscaled copy, made on the phone in the background like Pixel's Super Res Zoom. It uses Real-ESRGAN (general x4v3, BSD-3-Clause, a 9.8 MB model run with ONNX Runtime). The detail level is picked to suit the phone and the noise reduction follows the light; both can be set in Settings. The original is always kept. Works with 12 MP photos on the rear camera.

### Improved
- Night: the sharpest of the first frames is now the reference, shaken frames are left out, and the rest are merged region by region, so a frame with hand shake or a moving subject no longer blurs or doubles edges.
- Night: the countdown, its dial and a progress ring around the stop button appear as soon as you press the shutter, and the countdown never jumps back up.

## [1.2.8] - 2026-12-05

### Improved
- Photo: MAX on the rear camera can now use the sensor's high-resolution sizes (for example 50 MP) that many phones list only outside the standard stream sizes. 12MP is unchanged.
- Portrait keeps the unblurred original by default. If you never changed Settings > Keep original portraits, it is now on; a setting you turned off stays off.
- Panorama's guide dots and target circle have a thin dark outline, so they stay visible over bright or white subjects.

### Fixed
- The screen no longer times out while the viewfinder is showing, which used to lock the phone and stop a video recording.
- Portrait's live blur preview no longer blurs the whole frame, subject included, for a few seconds when no face is in view. It now waits until the subject is found, and fades out more softly when the phone moves.

## [1.2.7] - 2026-12-04

### Added
- Portrait: tap and hold on a pet or an object to make it the subject when no face is in view. The live blur preview shows which subject the photo will keep sharp.
- Manual shutter speeds slower than 1/30 s no longer slow the viewfinder down to a few frames a second: it keeps running smoothly and shows how bright the photo will be, and only the photo uses the long exposure.
- Portrait's shutter button shows a portrait icon.

### Improved
- Portrait estimates depth with Depth Anything V2 Small instead of MiDaS small. Edges are cleaner, the blur grades more evenly with distance, and pets and objects without a face are picked out more reliably. With people in the frame, things far behind them that the person cut-out had included (fan blades, items on a shelf) are now blurred, and faces that do not belong to a person (a dog's face) no longer make it look for a person. The depth model runs with ONNX Runtime (MIT, from Maven Central, native library only). The app still has no network access. Each APK is about 70 MB larger.
- Night in dark rooms: the camera first takes a test frame and raises the exposure if it comes out too dark, instead of trusting an auto-exposure that has hit its limit. Frames can be up to 1/3 s long with optical stabilization, and a capture takes about 3 seconds (6–12 frames) instead of up to 8, so a dark hallway shows the room instead of coming out black. Very dark scenes are brightened only as far as the light gathered allows, so they stay dim rather than getting noisy.
- The in-camera settings sheet opens at full height instead of stopping halfway with the rows in a small scrolling area.

### Fixed
- When Portrait photos are queued, each shot's blurred and original photos stay next to each other in the gallery.

## [1.2.6] - 2026-12-01

### Added
- Portrait finds people with an on-device person-segmentation network (PP-HumanSeg, run with OpenCV) instead of color matching alone, so hair, shoulders, raised hands and people whose clothes match the background are cut out far more reliably. The previous method remains as the fallback.
- Portrait blur is graded by distance, using an on-device depth estimate (MiDaS small): things close to the subject are blurred a little, things far behind a lot, as a real lens would.
- Portrait works without a face: a pet, an object or a person seen from behind is picked out by its distance.
- Portrait shows a live preview of the background blur in the viewfinder. It steps aside while the picture is moving and fades back in once it is steady.
- Tap to focus holds: the spot stays in focus and metered, shown by a small marker, until you turn the camera away, tap elsewhere or switch mode. If nothing sharp is found there, the spot is still used for exposure and autofocus carries on.
- AE/AF lock: long-press the viewfinder to lock focus and exposure, then recompose. Tap the "AE/AF lock" label or anywhere else to release it. Night, HDR and RAW shots keep the locked focus distance.
- Night captures keep the viewfinder live instead of dimming the screen: a "Hold still" prompt, an aim guide that shows how far the camera has drifted, a countdown dial with the seconds left, and a stop button on the shutter that finishes early with the frames taken so far.
- Panorama's guide line is now a level: it follows the real horizon and turns yellow when the phone is straight.
- The two Portrait models ship inside the app (Apache-2.0 and MIT licensed; sources, checksums and license texts are in the APK and in `app/src/main/assets/models/NOTICE.txt`) and run on the device with OpenCV; there is no separate ML runtime and the app still has no network access. Each APK is about 73 MB larger.

### Improved
- Portrait frees the shutter right after the shot; the photo is blurred and saved in the background, also if you leave the app meanwhile (the app now declares the foreground-service permission for this and nothing else). Up to two photos can be waiting before the shutter pauses.
- Portrait face brackets and the "move closer" hint also work with the phone held sideways.
- A tap on the viewfinder focuses immediately instead of after a short wait for a possible double tap.
- New installs start with Auto Night and the framing hints (levels) switched on. Existing settings are kept.
- During a Night, HDR or Long exposure capture the mode row, camera flip and gallery buttons are locked, and Back no longer interrupts it. Back also cancels a running timer and closes the manual controls first.
- Settings: the "Buy me a coffee" card sits above the About section.

## [1.2.5] - 2026-11-25

### Fixed
- F-Droid could not verify 1.2.4 against the signed GitHub APKs: the ART startup profile that the build packs into the APK (`baseline.prof`) comes out slightly different on each build machine. Release APKs no longer include it, so F-Droid's build matches and ships with the developer's signature. The first launch after installing may be marginally slower.

## [1.2.4] - 2026-11-25

### Improved
- Release builds are reproducible. The native image-processing library no longer embeds the paths it was built from, so F-Droid can verify its build against the signed APKs on the GitHub release and ship them with the developer's signature. F-Droid and GitHub installs can be updated from either source without reinstalling.

## [1.2.3] - 2026-11-24

### Improved
- Night photos are much brighter and have real contrast, closer to what a phone's night mode produces. The merge used to brighten by at most 2.6 EV toward a dim target with a curve that flattened everything, so dark scenes stayed dark and grey. It now measures the merged frames and brightens by up to 5 EV to just under middle grey, held back when a lit part of the scene would wash out (a lit building under a black sky sets the exposure, not the sky), and applies a contrast curve that lets the deepest shadows fall to black. A scene that is already bright comes out unchanged.
- Colored lights keep their color in Night photos: warm windows and neon signs roll off toward their own color instead of fading to white.
- Very dark scenes use up to 20 frames (previously 14) to hold down the noise that the stronger brightening reveals.

### Fixed
- Shadows in Night photos could carry a grey or purple haze: the sensor's black level is now measured per color channel and removed before brightening.

## [1.2.2] - 2026-11-24

### Improved
- Scanned QR codes and barcodes now appear as a large white chip just above the zoom buttons instead of under the top bar, so the link or action is within thumb reach on big phones.

### Fixed
- Shorter freeze after stopping a Slow motion or Time lapse recording (and after every mode switch): the list of slow-motion speeds is now looked up once per camera, off the main thread, instead of re-reading every camera's details each time the camera restarted.
- Back no longer closes the app from a video mode: it returns to the photo mode you came from (and from Night, Portrait, Long exposure or Panorama to Photo). In Photo, Back still leaves the app.

## [1.2.1] - 2026-11-22

### Added
- Settings → About: links to the source code on GitHub, the changelog and the issue tracker, the GPL-3.0 license notice and the open-source library licenses, plus a "Buy me a coffee" link to support development. Links open in your browser; the app itself still has no network access.
- Slow motion: live viewfinder while recording (Time lapse too) instead of a dark "Recording..." screen. After you stop, the last frame stays up until the normal viewfinder is back.
- Slow motion speed choice: 1/4x (120 fps) or 1/8x (240 fps), showing only the rates your camera supports; the choice is remembered. 1/8x records at up to 720p on most phones. The speed button at the bottom right shows the current speed and opens the Speed control, next to Exposure, in the adjustments row.
- Exposure adjustment in Slow motion and Time lapse: the adjustments row now opens there too (Exposure, plus Speed in Slow motion).

### Improved
- Photo modes are now ordered Long exposure · Portrait · Photo · Night · Panorama, so Night sits right next to Photo.
- Video modes are now ordered Slow motion · Video · Time lapse, so Video sits in the center like Photo does in its row.
- Slow motion picks the largest 16:9 size for the chosen speed and scales the bit rate to it, and switching to Slow motion on a camera without high-speed video says so right away instead of only when you press record.
- The recording timer starts when frames actually reach the file, so in Slow motion and Time lapse (which first open the camera) it no longer runs ahead of the clip.
- Redesigned settings screen: collapsing large title, settings grouped into rounded cards with an icon for each setting, check-mark switches, an app info card (icon, version) and more accessible switches and choice dialogs (the whole row toggles; radio options are announced as a group).
- Portrait no longer cuts off dark shoulders: a black shirt against a dark wall keeps its natural rounded shoulder outline instead of being blurred along a straight vertical line.
- Refreshed camera screen: status icons (12MP/MAX badge, FHD/4K badge in Video, flash, timer, macro) line up on the left of the top bar, the shutter has a dark ring (Slow motion and Time lapse show their icon on a white disc), the gallery and flip buttons are rounded squares, and the selected mode, zoom preset and photo/video toggle use the Material You accent. Tapping the FHD/4K badge switches video resolution.
- Redesigned in-camera settings sheet: always dark and see-through, large title with a "…" button for all settings, the current value of each setting in large accent text, and every option (including on/off settings that used to be switches) as an icon button; the selected one turns into an accent circle. Slow motion and Time lapse show their few settings on one page.
- Redesigned manual controls: a row of tools (Reset All, Exposure, ISO, Shutter speed, Focus, White balance) replaces the mode row, the selected tool opens a sliding tick dial above the shutter with its value shown above it, and a strip at the top shows which controls are automatic or manual. Exposure compensation is now part of manual controls too.

### Fixed
- Slow motion / Time lapse: stopping right after starting (while the camera was still opening) could leave the recording running in the background and fight the viewfinder for the camera; it now cancels cleanly with "Video too short".
- Stopping a Slow motion or Time lapse recording no longer freezes the UI while the video file is finalized, and the normal viewfinder only comes back once the recording has released the camera.
- Palm timer: a natural open palm held up beside your head now works; you no longer need to spread your fingers wide. Other people's faces in the shot are ignored.

## [1.2.0] - 2026-11-22

### Added
- Code scanner: EAN-13/EAN-8/UPC-A/UPC-E barcodes and several codes in one frame (OpenCV `QRCodeDetectorAruco` + `barcode::BarcodeDetector`, still on-device).
- Live outline of detected codes on the viewfinder (mapped with CameraX `CoordinateTransform`), with a short haptic tick for each new code.
- Result sheet with smart actions: join Wi-Fi through the system "Add network" dialog (no Wi-Fi permissions), add contacts (vCard/MECARD), add calendar events (iCalendar), write email/SMS, dial, open maps, web-search product numbers, plus Copy and Share.
- Scan a code from an image (top-bar button in Photo mode, and from the result sheet) via the system Photo Picker; tries an inverted pass for light-on-dark codes.
- Unit tests for the payload parser (`CodePayloadTest`).
- Portrait: adjustable background blur (ƒ/1.4–ƒ/16 aperture pill above the zoom buttons; remembered).
- Portrait: live face brackets on the viewfinder showing who stays sharp, plus "No face found" / "Move closer" hints.
- Portrait: "Keep original portraits" setting (Settings → Photo) also saves the unblurred photo.
- Portrait zooms like a portrait lens (as in Google Camera): the rear camera starts at 2x with 1x/2x buttons and pinch from 1x to 3x; the front camera starts at its full view with .7x/1x buttons and pinch up to 2.9x.
- Wide selfie cameras (e.g. Pixel) label their full view ".7x" and offer a "1x" crop, matching Google Camera.
- Top-down leveler: after the camera points straight down for a second, a center circle and a bubble dot appear; level the phone to bring the dot into the circle (it turns the accent color).
- Flash setting "Auto Night" (like Pixel's Auto Night Sight): no flash, and Photo-mode shots in a dark scene automatically use the Night pipeline. A moon appears on the shutter (and the top-bar icon turns the accent color) when the next shot will be a night shot. The flash options are now Auto Night / Auto flash / On / Off; a previously saved "Auto" becomes Auto flash.

### Improved
- Smoother UI: pinch zoom, zoom-preset glides and Panorama no longer redraw the whole camera screen every frame, pinch zoom no longer drops steps when several touch events arrive in one frame, and turning the phone or fading controls animates without recomposing the controls.
- Links that hide their real host (`user@host`) or aren't https show a warning before opening.
- QR text that isn't valid UTF-8 falls back to ISO-8859-1 instead of being passed to JNI as-is.
- Wi-Fi passwords are copied as sensitive clipboard content; the copy toast only shows below Android 13.
- Portrait rendering rebuilt (`PortraitEngine.cpp`): lens-style disc bokeh in linear light with glowing highlights instead of a Gaussian blur, guided-filter matte refinement for cleaner hair and edges, grain matched to the sharp subject, head-and-shoulders segmentation prior, small holes in the subject filled.
- Portrait handles group shots: every prominent face is kept sharp (not just the largest).
- Portrait blur is even around the head and shoulders: background next to the subject (chair backs, shelves behind dark hair or a dark shirt) no longer stays sharp in patches, hair and ears stay sharp, and the soft edge has a consistent width.
- Portrait uses the camera's face-priority focus/exposure/white balance when available.
- The horizon leveler only appears when the phone is held in landscape (like Pixel's framing hints), with fixed side marks and a line that follows the horizon.
- Tap-to-focus holds on the subject until the phone is turned away (about 10°), instead of drifting back to continuous autofocus after 5 s. It also uses a smaller, more precise focus region.
- Mode selector: swiping the mode row snaps the nearest mode to the center and switches to it (with a haptic tick as each mode passes the center); the selected mode always sits centered, including the first and last modes.
- Zoom buttons follow the phone's actual lenses (e.g. .5 / 1x / 2x / 5x on a Pixel Pro). There are no digital-only stops like 10x; pinch still zooms all the way. Sensor-crop variants of the same lens, which Pixels list as extra cameras, no longer add a bogus 10x.
- Zoom buttons (and Portrait's aperture pill) float inside the bottom of the viewfinder instead of straddling its edge.
- UI orientation changes now use hysteresis, and the orientation no longer flips while the phone lies flat.
- Faster, smoother mode switching: Video, Slow motion and Time lapse switch without reconfiguring the camera at all, and Photo ↔ Video keeps the camera open and the viewfinder streaming (only the capture session is reconfigured). Video stabilization and the frame-rate pin are now applied live, so changing them no longer restarts the camera.
- Transitions: the viewfinder cross-fades from a blurred last frame instead of freezing or flashing black while the camera restarts (camera flip, Portrait/Panorama, after Night/HDR); the mode row cross-fades between photo and video modes; the selected mode pill and the photo/video toggle highlight animate.
- Redesigned shutter: a white ring around a white (photo) or red (video) disc that springs into a small stop square while recording, shrinks when pressed and bounces back, sends a ring pulse on each photo, and turns into a progress ring during Night/HDR/Long exposure captures. Haptic feedback on tap and hold. The video-snapshot button is now a miniature photo shutter, and the side buttons cross-fade when recording starts or stops.
- Smooth zoom presets: tapping .5x / 1x / 2x / 5x glides the zoom over ~0.2–0.4 s (evenly paced per doubling, so lens switches happen mid-move instead of as a cut) and the white highlight slides to the tapped preset while its label counts to the new value. Pinch stays immediate and interrupts a glide. Volume-key zoom glides too. Light haptic tick on preset taps.
- The recording time moved to a pill at the top of the viewfinder with a blinking red dot (pause icon while paused).
- Night mode rebuilt: AE meters with the slowest frame rate, frames use up to 4x the metered exposure time (max 1/8 s, less when zoomed in), darker scenes get more frames (8–14), white balance is locked across the burst, and the merge is brightened in linear light (auto gain from the scene's log-average luminance, black point, highlight roll-off instead of clipping, 12-bit averaging against banding) with chroma noise removal.
- Night photos are sharper and free of banding: frames are aligned to a fraction of a pixel (previously to the nearest ~4 px, which smeared detail), captured with light noise reduction and OIS, and limited to 1/15 s on phones without OIS. The merge is processed at 16 bits, sharpened once and dithered, replacing the 8-bit local-contrast step that drew contour lines across smooth dark walls.
- The shutter's progress ring (and the "Hold still" spinner) now fill as a Night, Auto Night, Long exposure or HDR shot meters, collects its frames, merges and saves. Previously the ring stayed empty, and Photo-mode HDR showed no ring at all.
- Long exposure rebuilt for higher quality:
  - Each frame is as long as hand-holding allows (up to 1/8 s with OIS) at the camera's lowest ISO, and frames run back to back. Motion now smears smoothly instead of leaving stepped copies, and noise is lower. Brightness still follows the metering and the brightness slider.
  - 16–32 frames covering about 2 seconds, instead of a fixed 16.
  - Frames are averaged in linear light, like one continuous exposure. Light trails and white water are no longer dimmed and muddied, and the result is kept at 16 bits and dithered, so skies don't band.
  - Light trails: headlights and street lights moving through a dark scene come out as bright, saturated trails instead of faint gray streaks.
  - Static parts of the scene are sharper. Frames are aligned against up to three detailed areas instead of one, so moving water or traffic can no longer pull the alignment off, and the merge is sharpened once (frames are captured without in-camera sharpening).
  - Frames use light noise reduction, which keeps texture and avoids slowing the frame rate.
- Night and Long exposure tolerate a lost frame: the shot is merged from the remaining frames instead of failing or timing out. If a capture does time out, its memory is freed.
- The low-light detector accounts for the camera's post-RAW digital boost and needs two readings in a row to change, so it no longer flickers after the camera restarts.
- Controls only appear where they work. One shared rule (`ModeCapabilities`) now decides both which pipeline a shot uses and which controls each mode shows:
  - Flash offers only what the mode supports: Portrait has no Auto Night, video modes show torch on/off, and RAW + JPEG, Night, Long exposure and Panorama have no flash button.
  - The 12MP/MAX chip hides when HDR or RAW + JPEG decides the resolution.
  - The timer is not used in Panorama, and the MACRO chip only shows in Photo and Portrait.
  - Holding the shutter acts as a tap where there's no QuickTake.
  - Slow motion and Time lapse show no snapshot button or zoom row while recording.
  - The quick settings sheet only lists rows that apply to the current mode, and explains when HDR isn't used (flash on, RAW + JPEG).
- Manual controls (Tune) are dimmed in modes that ignore them (Night, Long exposure, Panorama, Slow motion, Time lapse, Photo with HDR). The panel closes when you switch to such a mode, and Auto Night stays off while manual ISO or shutter is set.
- The torch now stays on while recording Slow motion and Time lapse.
- While recording, the mode row, photo/video toggle, settings button and top-bar chips are locked and dimmed (changing them used to restart the camera and end the recording).
- Switching mode or camera now starts fresh: brightness returns to 0, the tap-focus lock is released and the manual controls panel closes (its values are kept for next time). These used to carry over invisibly.
- Panorama always starts at 1x instead of keeping the zoom from the previous mode.
- On the front camera, Photo now says when HDR or RAW + JPEG is on but can't be used there, instead of quietly taking a normal photo.
- Settings cleanup: the quick settings sheet and the full settings screen use the same names (HDR, Grid, Framing hints, Stabilization, 12MP), the grid is chosen with buttons like every other row, and photo resolution and file format can now also be set in the full settings.
- Macro focus is simply Off or On. The old default "Auto" behaved exactly like Off and now loads as Off.
- Removed settings that were stored but never did anything (Top Shot, Motion Photo, lens selection, Ultra HDR, HEIF, video codec and a few leftovers). Changing the photo resolution no longer restarts the camera.

### Fixed
- Night photos came out darker than the viewfinder: the manual exposure dropped the post-RAW sensitivity boost that auto-exposure adds in the dark (e.g. on Pixels), and the old tone map barely brightened. The boost is now carried over and the result is brightened. The HDR bracket's 0 EV frame had the same boost problem.
- The shutter no longer jumps up when recording starts (the recording timer used to sit underneath it and push it up).
- A shutter touch that turns into a swipe no longer counts as a long press and starts QuickTake.
- Zoom no longer silently resets to 1x on the camera (while the zoom buttons still showed the old value) after a mode switch.
- Switching between Photo and Video now clears stale code and low-light suggestions, and is ignored during a panorama sweep.
- Portrait no longer processes full-sensor (e.g. 50 MP) bitmaps: input is capped at ~12.6 MP, avoiding very slow captures and out-of-memory failures.
- Tap-to-focus focused and metered on the top-left corner of the frame instead of the tapped spot: normalized coordinates were passed to `PreviewView`'s pixel-based metering factory.
- Opening the camera with the power-button double-press while the phone is unlocked no longer starts the restricted lock-screen camera (no gallery or image scan, closing as soon as you leave). Only the secure lock-screen launch is restricted now.
- Pressing the shutter or volume key while a Night, HDR or Long exposure shot was still processing started a second capture.
- With a timer set, tapping the shutter to stop a panorama sweep started a countdown instead of stopping.
- Double-tap camera flip, pinch zoom and volume-key zoom could disrupt a panorama sweep.
- Turning off manual controls didn't apply to RAW + JPEG shots, which kept the old manual ISO/shutter/focus. Setting only ISO or only shutter now fills in the other value the same way in the preview and the photo.
- Night, HDR and RAW shots taken right after switching cameras could be cropped, using the previous camera's zoom.
- The flash never fired with HDR on, because HDR shots can't use it. With Auto flash or On, Photo now takes a single flash shot and HDR applies when the flash is Off or Auto Night.
- HDR on phones without manual sensor control ignored the brightness slider.
- A failed Slow motion or Time lapse recording (e.g. stopped too quickly) gave no message and could leave QuickTake stuck in video mode.
- Slow motion on the front camera could silently record from the rear camera; it now says it isn't available on the front camera.
- The screen flash no longer blinks when a tap starts or cancels the timer, starts a Slow motion or Time lapse recording, or is ignored while a shot is processing.
- Night, Long exposure, HDR and RAW + JPEG photos ignored the aspect ratio and always came out 4:3. They now match the viewfinder: 16:9 uses a 16:9 sensor size and Full is cropped to the screen's shape. The DNG still keeps the whole sensor.
- With the Full ratio, photos showed much more than the viewfinder (the whole 4:3 frame). They are now cropped to what the screen showed.
- Tap-to-focus was ignored by Night, Long exposure, HDR and RAW + JPEG shots, which refocused on the center. They now focus and meter on the tapped spot until the focus lock is released.
- "Keep selfies as seen" was ignored by Night and Long exposure on the front camera and by front-camera videos.
- The palm-timer face and hand boxes could stay on screen after switching modes or turning the palm timer off.
- The palm timer rarely started: lowering your hand (or a missed frame) during the 1-second lock-on canceled the countdown. Once your palm is recognized, the timer now always starts.
- Palm timer: works with the phone held sideways, finds people a few meters away (higher-resolution face search, hand search at full resolution around the face), and recognizes a raised hand when a bare forearm or shoulder is in view.
- US English spelling throughout the app and docs (e.g. "blur centers on the subject").
- Lock-screen camera: the thumbnail showed your newest gallery item (which could be a private photo) before you took anything. It now only shows photos from that session, and opening the photo or "All settings" asks you to unlock first.
- Hold-to-record felt laggy: a hold now starts after 0.3 s instead of 0.5 s, and in Photo/Portrait the shutter switches to its recording state right away instead of waiting for the camera to switch to video.
- The start-recording chime was picked up by the microphone at the beginning of videos. The audio stays muted while the chime plays, and the stop chime now plays after the recording has stopped.

## [1.1.0] - 2026-11-18

### Added
- System theming: Material You dynamic colors from the wallpaper and automatic light/dark (`ui/theme/Theme.kt`). Settings and the quick-settings sheet follow the system theme; the viewfinder stays dark but uses the system accent.
- Proper monochrome launcher icon for Android 13+ themed icons.
- Long exposure mode (aligned multi-frame average that blurs moving water/traffic).
- Time lapse video mode (Camera2 + MediaRecorder, 2 fps capture played at 30 fps).
- On-device QR code suggestions (OpenCV QRCodeDetector): open links/phone/email/maps or copy text.
- Low-light suggestion chip that offers Night mode in dark scenes.
- HDR as a photo option (quick settings → More, and Settings → Photo) instead of a separate mode.
- Video frame rate (Auto/30/60 fps when supported) and Record audio options.
- Volume key action: Shutter, Zoom or Volume (replaces the on/off volume-shutter toggle; old value migrated).
- Double-tap-to-switch and low-light suggestion toggles; Device storage info in Settings.
- Licensed under GPL-3.0-or-later (`LICENSE`).
- Brightness (exposure compensation) slider next to the tap-to-focus ring.
- One-tap flash toggle in the top bar; flash "On" acts as a torch in video.
- Video settings: 1080p/4K resolution and stabilization toggle (new `videoStabilization` preference).
- Macro focus mode (AF macro) with top-bar indicator.
- White-balance presets and real hardware ranges in manual controls.
- Double-tap the viewfinder to switch cameras.
- Permission screen with "Allow" and "Open settings" actions.
- F-Droid readiness: fastlane metadata (`fastlane/metadata/android/en-US`), APK dependency-info blob disabled, optional per-ABI builds via `-PabiFilter=<abi>`.
- Audio recording for videos (RECORD_AUDIO requested at first launch; optional).
- Working photo/video geotagging using the framework LocationManager (no Play Services).
- EXIF (date, make/model, GPS) on all processed images; images are written as pending MediaStore entries.
- HDR mode exposed in the photo mode list.
- RAW + JPEG save mode now captures a DNG to DCIM/Camera via Camera2.
- QuickTake: long-press the shutter in Photo/Portrait to record a clip.
- About section in Settings.

### Improved
- Mode rows now: Night · Portrait · Photo · Long exposure · Panorama, and Slow motion · Time lapse · Video (HDR removed from the row). Mode lists/labels centralized in `CameraModes`.
- Settings reorganized into General / Composition / Fast access / Photo / Video / Advanced / About; quick-settings timer is Off/3/10 s.
- Volume-key auto-repeat no longer fires bursts of shots.
- Layout: viewfinder anchored under the top bar so the shutter row never overlaps it; tighter bottom controls; centered mode carousel; live zoom value in the zoom pill; control icons rotate with the device; duplicate top flip button removed.
- Manual controls redesigned (logarithmic ISO/shutter, Auto chips, Reset) and applied live instead of rebinding the camera on every slider move.
- Full-screen processing overlay only for Night/HDR/Portrait; quick photos show a spinner on the thumbnail.
- Settings sheet split into Photo / Video / More tabs.
- Grid button cycles through all grid types.
- Removed all Google/proprietary dependencies: MediaPipe (pulled Firebase telemetry), TensorFlow Lite, Coil/OkHttp, Material Components, AppCompat, unused Hilt/KSP entries.
- OpenCV now comes from the official Maven Central AAR (prefab) instead of a 962 MB vendored prebuilt SDK.
- Night mode rewritten: AE/AF warm-up, manual longer-exposure burst, MTB alignment, temporal averaging and shadow-lifting tone map (native OpenCV).
- HDR rewritten: deterministic manual exposure bracket (-2/0/+2 EV) fused with MTB alignment + Mertens exposure fusion.
- Portrait rewritten: framework face detection seeds OpenCV GrabCut; halo-free background blur.
- Palm timer rewritten without ML models: face-calibrated skin segmentation + convexity-defect finger detection.
- Panorama UI redone to match Google Camera: tap the shutter and pause briefly on the dots (a frame is only taken after holding the dot in the circle for ~0.4 s; panning past a dot points you back to it), which gives sharp, level frames, yellow guide line and direction arrow, live corner preview that grows into the panorama, and a minimal capture screen with just the stop button.
- Panorama rebuilt from scratch: tap once and sweep left or right. Frames are projected onto a cylinder and tracked by image content (no sensor dots), keyframes are picked automatically, exposure/white balance are locked for the sweep, and the focal length self-calibrates when lens metadata is wrong. Live 360° preview strip, level guide and hints (slow down / tilt / lost track); stops automatically at a full circle. Stitching refines every pair at half resolution, levels drift, matches exposure, cuts min-cost seams with local multi-band blending and crops to a clean rectangle, at the full analysis resolution (~1600 px tall) instead of an upscaled 0.4× mosaic.
- Slow motion now encodes at 30 fps for true slow-motion playback and writes straight to MediaStore.
- Flash control is now a real Off / Auto / On setting.
- Settings cleaned of non-functional placeholders; Palm timer is off by default.

### Fixed
- Panorama: the native engine was freed after the first panorama but still used by the analyzer for the next one (use-after-free).
- Pinch-zoom started from a stale zoom value after tapping a zoom preset.
- Manual focus slider could get an empty range (hard-coded capabilities).
- Preview froze after a Night/HDR capture (CameraX was never rebound).
- Night mode saved a 1x1 image and destroyed the shared EGL context, breaking 12 MP binning afterwards.
- Portrait never blurred the background (opaque mask composited with SRC_IN; segmentation model was a 0-byte file).
- Photos/videos taken in landscape were saved in portrait orientation.
- Top flip-camera button, manual-controls button and thumbnail tap did nothing.
- Zoom presets/capabilities were read before the camera finished binding.
- Sensors stayed registered while the app was in the background.
- YUV conversion ignored row strides (corrupted frames on some devices).
- Slow-mo restore used a destroyed handler and conflicted with CameraX holding the camera.

## [1.0.7] - 2026-08-02

### Improved
- Lifecycle Management: Refined CameraX and Camera2 providers for more reliable engine transitions and resource cleanup.
- Capture Engine: Enhanced the Hybrid Capture Engine logic to better handle edge cases during rapid mode switching and initialization.
- UI/UX Stability: Updated HudOverlay and CameraViewModel to ensure smoother UI state synchronization and robust error handling.
- Performance: Optimized resource allocation in the capture pipeline to reduce latency during consecutive photo captures.

## [1.0.6] - 2026-08-02

### Improved
- Panorama Stitching: Significant optimizations to the native C++ engine for faster processing and better seam blending.
- Real-time Guidance: Refined HUD feedback for panorama capture, providing more accurate alignment indicators.
- Memory Management: Enhanced frame buffer handling in the Native Bridge to reduce peak memory usage during large panorama captures.
- Stability: Improved error recovery and state synchronization between the UI and native engine.

## [1.0.5] - 2026-08-02

### Added
- Native Panorama Engine: Implemented high-performance C++ panorama stitching using OpenCV via JNI.
- Panorama Mode: New capture mode with real-time frame alignment and guidance in the HUD.
- Native Bridge: Introduced NativePanoramaBridge for efficient data transfer between Kotlin and C++.

### Improved
- Frame Processing: Implemented frameskip optimization in GpuImageProcessor to maintain high preview frame rates during heavy processing.
- UI Feedback: Added dedicated panorama progress and alignment indicators to HudOverlay.
- Settings: Expanded user preferences to include panorama quality and stitching options.

## [1.0.4] - 2026-08-02

### Added
- Gesture Result Model: Introduced GestureResult to standardize interaction reporting between the analyzer and ViewModel.
- Modern Icon Set: Added a new modern camera icon and updated launcher assets for a fresher visual identity.

### Improved
- Advanced Gesture Support: GestureAnalyzer now handles double-taps for camera switching and long-presses for AF/AE locking.
- Portrait Segmentation: Optimized the PortraitSegmenter pipeline for reduced latency and better edge detection.
- HUD Feedback: HudOverlay now includes dynamic visual indicators for gesture interactions and lock states.
- Engine Stability: Refined CameraX and Camera2 providers to ensure consistent state transitions and error recovery.

### Fixed
- Asset Handling: Updated build configuration to prevent compression of TFLite and task models, ensuring faster loading.

## [1.0.3] - 2026-08-02

### Added
- GPU Image Processing: Implemented a high-performance GLSL-based processing pipeline including pixel binning and multi-frame alignment.
- Advanced Shaders: Added custom shaders for night sight merging and passthrough rendering.
- Settings Infrastructure: Introduced SettingsActivity and integrated Jetpack DataStore for persistent user preferences.
- Gesture Analysis: Added dedicated gesture analyzer for intuitive camera control interactions.
- Streaming Frame Buffer: Implemented a new buffer management system for continuous frame processing.

### Improved
- Hybrid Capture Engine: Refined engine switching logic for better stability and performance.
- UI/UX: Updated HudOverlay and SettingsSheet for better accessibility and visual clarity.
- Portrait Mode: Enhanced AI-powered background segmentation and bokeh processing.

## [1.0.2] - 2026-08-01

### Added
- Redesigned UI/UX: Completely overhauled the interface to match Google Camera App aesthetic.
- Smart Icon Rotation: Added sensor-based icon rotation that keeps controls upright while locked in portrait mode.
- Dynamic Zoom: Implemented hardware-aware zoom switcher with presets detected from physical camera capabilities.
- Auto Leveler: Horizon leveler now automatically appears when the device is rotated to landscape.

### Fixed
- Build Optimization: Resolved Kotlin daemon crash and enabled incremental compilation for faster builds.
- Gradle Modernization: Upgraded AGP to 8.7.3 and migrated to Kotlin 2.0.21 with the new Compose compiler plugin.
- Clean Code: Fixed multiple lint and compiler warnings across the codebase.

## [1.0.1] - 2026-08-01

### Fixed
- Autofocus: Implemented proper AF/AE metering flags and auto-cancel duration.
- Thumbnails: Fixed UI update logic to show the latest captured media immediately.
- Video Mode: Fixed shutter button appearance and implemented actual video recording in CameraX.
- Night Mode: Resolved a crash by synchronizing burst frame capture and background processing.
- Pro Mode: Fixed preview freeze by migrating manual configuration to CameraX-Camera2 interop.

## [1.0.0] - 2026-07-15
- Initial release with Hybrid Capture Engine.
- Basic support for Photo, Video, Night, and HDR modes.
