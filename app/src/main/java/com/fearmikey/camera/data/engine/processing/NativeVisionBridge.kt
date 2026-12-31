package com.fearmikey.camera.data.engine.processing

import android.graphics.Bitmap
import java.nio.ByteBuffer

/**
 * JNI bridge to the OpenCV-based computational photography primitives in
 * `app/src/main/cpp/vision_jni.cpp`. All functions are thread-safe as long as a
 * given night-stacker pointer is only used from one thread at a time.
 *
 * Bitmaps passed to native code must be [Bitmap.Config.ARGB_8888].
 */
object NativeVisionBridge {
    init {
        System.loadLibrary("panorama_engine")
    }

    // Night / Long exposure: aligned temporal merge of a YUV_420_888 burst. [longExposure]
    // accumulates linear light + per-pixel peak instead of the night 8-bit sum. [fullRange]: the
    // frame's values run from 0 to 255 (YuvRange), else video range.
    /** Night: finish that many times brighter than usual (the user's exposure correction). */
    external fun nativeNightSetBias(ptr: Long, bias: Float)
    external fun nativeNightCreate(width: Int, height: Int, longExposure: Boolean, zoom: Float): Long
    external fun nativeNightAddFrame(
        ptr: Long,
        y: ByteBuffer,
        u: ByteBuffer,
        v: ByteBuffer,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        fullRange: Boolean,
    ): Boolean
    external fun nativeNightFrameCount(ptr: Long): Int
    // Night: brighten in linear light by max(minGain, measured gain), at most maxGain and 5 EV,
    // with a black point, highlight roll-off, contrast curve and chroma denoise. Long exposure:
    // linear mean x minGain with light-trail recovery (maxGain unused). Both are sharpened once
    // and dithered from 16 to 8 bits.
    external fun nativeNightFinish(ptr: Long, out: Bitmap, rotationDegrees: Int, minGain: Float, maxGain: Float): Boolean
    // Night: the merge so far, area-averaged to the size of [out] and tone mapped like the photo.
    // False before the reference frame is picked.
    external fun nativeNightPreview(ptr: Long, out: Bitmap, rotationDegrees: Int, minGain: Float, maxGain: Float): Boolean
    // The log lines of this burst so far.
    external fun nativeNightReport(ptr: Long): String
    external fun nativeNightRelease(ptr: Long)

    // Gyro delay (PictureMotion.cpp): gray copy of an RGBA frame, its long side at most 320, and how far the
    // picture moved since the frame before: [out] = right, down (pixels), clockwise turn (radians), growth,
    // and the number of places with enough detail to follow (also when it returns false).
    // One thread at a time per pointer.
    external fun nativeMotionShrink(rgba: ByteBuffer, width: Int, height: Int, rowStride: Int, out: ByteArray, outWidth: Int, outHeight: Int): Boolean
    external fun nativeMotionCreate(): Long
    external fun nativeMotionNext(ptr: Long, gray: ByteArray, width: Int, height: Int, out: FloatArray): Boolean
    external fun nativeMotionRelease(ptr: Long)

    // Zoom Enhance burst (ZoomBurst.cpp): multi-frame super-resolution merge of a YUV_420_888
    // burst onto a gridWidth x gridHeight grid (sensor orientation), every frame center-cropped
    // by [crop] first. 0 when it can't be created. One thread at a time per pointer.
    external fun nativeZoomBurstCreate(gridWidth: Int, gridHeight: Int, crop: Float): Long
    external fun nativeZoomBurstAddFrame(
        ptr: Long,
        y: ByteBuffer,
        u: ByteBuffer,
        v: ByteBuffer,
        width: Int,
        height: Int,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        fullRange: Boolean,
    ): Boolean
    // Merged image into [gridOut] (grid size), turned upright by rotationDegrees and with the
    // brightness and color of [photo] (the upright still taken with the burst); [counts]
    // gets frames received, frames merged, percent of the picture the merged frames matched,
    // percent blown out in the merge but not in [photo].
    external fun nativeZoomBurstFinish(ptr: Long, rotationDegrees: Int, photo: Bitmap, gridOut: Bitmap, counts: IntArray): Boolean
    external fun nativeZoomBurstRelease(ptr: Long)

    // HDR: MTB alignment + Mertens exposure fusion. All inputs and output share one size.
    external fun nativeFuseExposures(inputs: Array<Bitmap>, out: Bitmap): Boolean

    // Portrait's person-segmentation network (PortraitSegNet.cpp): [model] is the ONNX file's
    // content in a direct buffer. Kept until nativeUnloadPortraitModels; without it nativePortraitBokeh segments with
    // GrabCut alone.
    external fun nativeLoadPortraitModel(model: ByteBuffer): Boolean

    // Portrait's depth network (PortraitDepthNet.cpp, ONNX Runtime), likewise: opens the file
    // as the viewfinder's (266 px, [preview]) or the photo's (518 px) session, each with its own
    // copy of the weights. Without it the blur is uniform.
    external fun nativeLoadPortraitDepthModel(model: ByteBuffer, preview: Boolean): Boolean

    // Frees all of Portrait's networks; waits for a run in progress (not on the main thread).
    external fun nativeUnloadPortraitModels()

    // Face detection (FaceNet.cpp, OpenCV DNN): [model] is face_detection_yunet_2023mar.onnx's content
    // in a direct buffer. Loaded once per process; use it through FaceLocator.
    external fun nativeLoadFaceModel(model: ByteBuffer): Boolean

    // Faces in the upright [bitmap] (ARGB_8888), searched at [maxSide] px: per face the box x y w h,
    // the middle of the eyes x y (pixels of [bitmap]) and the score. Null after an error.
    external fun nativeDetectFaces(bitmap: Bitmap, maxSide: Int, minScore: Float): FloatArray?

    // The palm timer's palm detection network (PalmDetector.cpp, ONNX Runtime): [model] is
    // palm_detection_full.onnx's content in a direct buffer. Loaded once per process.
    external fun nativeLoadPalmModel(model: ByteBuffer): Boolean

    // Palms in the upright frame [bitmap]: the network runs on each region of [regions]
    // (normalized {l, t, r, b, ...}), palms below [minScore] are dropped and each is checked for
    // an open hand. {networkMs, count, PalmCandidates.FIELDS values per palm} (read with
    // PalmCandidates.parse), or null without the model.
    external fun nativeDetectPalms(bitmap: Bitmap, regions: FloatArray, minScore: Float): FloatArray?

    // The palm timer's hand landmark network (HandLandmarks.cpp, ONNX Runtime): [model] is
    // hand_landmark_full.onnx's content in a direct buffer. Loaded once per process.
    external fun nativeLoadHandLandmarkModel(model: ByteBuffer): Boolean

    // Hand landmarks for palms nativeDetectPalms found in the same [bitmap]: [palms] holds per
    // palm the palm box l t r b, wrist x y and middle finger base x y (normalized). {networkMs,
    // count, HandLandmarks.FIELDS values per palm} (read with HandLandmarks.parse), or null
    // without the model.
    external fun nativeHandLandmarks(bitmap: Bitmap, palms: FloatArray): FloatArray?

    // Zoom Enhance's upscaler (ZoomEnhanceNet.cpp, ONNX Runtime): [model] is the ONNX file's
    // content in a direct buffer. Loaded once, by the first enhanced photo.
    external fun nativeLoadZoomEnhanceModel(model: ByteBuffer): Boolean

    // Zoom Enhance: [src] resized to inputWidth x inputHeight, upscaled 4x by the network
    // (denoise 0 = weak-denoise weights .. 1 = strong) and resized into [out]. False when no
    // model is loaded or a step fails ([out] may then be half written).
    external fun nativeZoomEnhance(src: Bitmap, inputWidth: Int, inputHeight: Int, denoise: Float, keepSigma: Float, out: Bitmap): Boolean

    // Zoom Enhance backends (ZoomEnhanceBackend ids; zoom::probeBackend): {ok (0/1), ms, cpuMs,
    // maxDiff, meanDiff} for one test tile on [backend] vs the CPU. Needs the model loaded.
    external fun nativeZoomEnhanceProbe(backend: Int): FloatArray

    // The backend nativeZoomEnhance tries first (the CPU redoes a photo if it fails).
    external fun nativeZoomEnhanceSetBackend(backend: Int)

    // The last nativeZoomEnhance run: {backend id it ran on, 1 if the chosen one failed}.
    external fun nativeZoomEnhanceLastRun(): IntArray

    // Portrait's live viewfinder blur: fills [overlay] (same size as the small upright [frame])
    // with the blurred background, alpha = background share (feathered), premultiplied, to be
    // drawn over the camera preview. With [farness] (the farness part of
    // nativePortraitPreviewDepth's result for a recent frame seen the same way up) the blur grows
    // with distance as in the photo; null = the full blur everywhere. With [subject] (its subject
    // part, while the picture has not moved since that frame) that is what stays sharp instead of
    // what the person network marks. False while no model is loaded.
    external fun nativePortraitPreview(
        frame: Bitmap, overlay: Bitmap, strength: Float, farness: FloatArray?, subject: FloatArray?
    ): Boolean

    // What grades the live blur: how far the background of the small upright [frame] is from the
    // subject, as {width, height, values...} ({0, 0} = no usable range), and when [faceBoxes]
    // (head boxes found in this frame, normalized {l, t, r, b, ...}; null = none) is empty or the
    // person network does not mark its main face (a dog's), also what the photo would keep
    // sharp, appended in the same form and followed by its focus (see PreviewDepth.parse).
    // [previousFocus] is that focus from the previous run while the scene is the same, else
    // negative: what is still at that distance stays the subject, so the blur does not jump
    // between two things about as good from one run to the next. Runs both networks (about a
    // second on a Pixel 10 Pro XL). Null without the models or when there is neither.
    external fun nativePortraitPreviewDepth(frame: Bitmap, faceBoxes: FloatArray?, previousFocus: Float): FloatArray?

    // How far the picture moved since the previous call, as a fraction of the frame's long side
    // (the fastest-moving part of the frame, so a person moving in a still room counts).
    // [rgba] is an analysis frame's RGBA_8888 plane (direct buffer); [state] is a FloatArray of
    // FRAME_MOTION_STATE_SIZE that the caller keeps between calls (zeroed = start over).
    // [shift] (2 floats, may be null) receives how far the picture as a whole moved, signed, in
    // long sides (x, y in the frame's orientation; NaN = unknown, e.g. a jump too large to
    // measure): a hand's shake adds up to nothing, a pan adds up (PictureDrift).
    // Returns -1 when there is nothing to compare with (first frame, new size, bad buffer).
    external fun nativeFrameMotion(
        rgba: ByteBuffer, width: Int, height: Int, rowStride: Int, state: FloatArray, shift: FloatArray?,
    ): Float

    const val FRAME_MOTION_STATE_SIZE = 2 + 64 * 64

    // Portrait: subject mask (the network's confirmed by a face; without a face what is at the
    // distance in focus, merged with the network's guess when they fit; else face-seeded
    // GrabCut) + guided-filter matte + lens bokeh (graded by the depth network's distance,
    // else uniform), applied to [bitmap] in place (PortraitEngine.cpp). [faceBoxes] holds
    // normalized (0..1) {left, top, right, bottom} per face (empty = none found); [strength]
    // 1.0 ~ f/2.8 (PortraitAperture); [focusX], [focusY] a held tap, normalized (NaN = none):
    // without a face the subject is what is at that spot's distance.
    // Returns 0 on failure, else bit flags: 1 = done, 2 = the network made the mask,
    // 4 = the blur is graded by depth, 8 = no face, the subject was found by distance
    // (2 | 8 = the network's mask merged with it), 16 = [depthOut] holds the depth.
    // [depthOut] (may be null): receives the depth network's relative disparity (larger =
    // nearer) of the unblurred frame, resized to [depthWidth] x [depthHeight], row-major
    // ("Editable blur", DynamicDepth). Untouched without a depth model.
    // [freeDepthNetwork] unloads the depth network once it has run, before the blur.
    external fun nativePortraitBokeh(
        bitmap: Bitmap, faceBoxes: FloatArray, strength: Float, focusX: Float, focusY: Float,
        depthOut: FloatArray?, depthWidth: Int, depthHeight: Int, freeDepthNetwork: Boolean,
    ): Int

    // QR codes + EAN/UPC barcodes in [bitmap]. Returns interleaved raw bytes
    // {format0, payload0, format1, payload1, ...} or null; [cornersOut] receives 8
    // normalized floats (4 corners) per code and its size caps the number of codes.
    // Use CodeDecoder rather than calling this directly.
    external fun nativeDecodeCodes(bitmap: Bitmap, cornersOut: FloatArray, tryHarder: Boolean, qrCodes: Boolean): Array<ByteArray>?

    // Open-palm detector (spread or relaxed fingers) next to the given face. [otherFaces]
    // holds normalized {left, top, right, bottom} per other person, whose skin is ignored.
    // Returns normalized {left, top, right, bottom} or null.
    external fun nativeDetectOpenPalm(
        bitmap: Bitmap,
        faceLeft: Float,
        faceTop: Float,
        faceRight: Float,
        faceBottom: Float,
        otherFaces: FloatArray?,
    ): FloatArray?

    // Scan mode (ScanEngine.cpp). Use DocumentScanner rather than calling these directly.
    // Document outline in [bitmap] (ARGB_8888): TL TR BR BL as x,y normalized 0..1, then
    // 1 (certain) or 0 (needs checking); null if none. Read it with DetectedDocument.fromNative.
    external fun nativeDetectDocument(bitmap: Bitmap): FloatArray?

    // Flattens the outline [cornersPx] (TL TR BR BL, pixels of [src]) into [out], whose size is
    // the page size, and applies the scan look [mode] (ScanFilter.nativeMode).
    external fun nativeWarpDocument(src: Bitmap, cornersPx: FloatArray, out: Bitmap, mode: Int): Boolean

    // Multi-shot scans (ScanMosaic.cpp). Use MultiShotScanner rather than calling these directly.
    // Where the close-up [shot] lies on [page]; read it with ShotMatch.fromNative. Null on failure.
    external fun nativeMatchScanShot(page: Bitmap, shot: Bitmap): FloatArray?

    // Draws [page] enlarged into [out] and returns a handle for the close-ups; 0 on failure.
    // End it with nativeScanMosaicEnd.
    external fun nativeScanMosaicStart(page: Bitmap, out: Bitmap): Long

    // Merges [shot], placed by its [match] (nativeMatchScanShot's result), into [out].
    external fun nativeScanMosaicAdd(mosaic: Long, page: Bitmap, out: Bitmap, shot: Bitmap, match: FloatArray): Boolean

    external fun nativeScanMosaicEnd(mosaic: Long)
}
