package com.paperflight.assist;

import java.util.Arrays;

/** Single-threaded detector for the paper-plane camera effect. All times are monotonic milliseconds. */
public final class FlightTracker {
    private static final double TURN = 2 * Math.PI;
    private static final int BINS = 240;
    private static final double STEP = TURN / BINS;
    private static final double[] COS = new double[BINS];
    private static final double[] SIN = new double[BINS];

    static {
        for (int i = 0; i < BINS; i++) {
            COS[i] = Math.cos(i * STEP);
            SIN[i] = Math.sin(i * STEP);
        }
    }

    public static final class Result {
        public final boolean detected, shouldTap;
        public final float tapX, tapY;
        /** Milliseconds after dispatchTimeMs. Only meaningful when shouldTap is true. */
        public final long delayMs;
        public final double planeAngle, sectorAngle, sectorHalfWidth;

        private Result(boolean detected, boolean tap, float x, float y, double plane,
                       double sector, double halfWidth, long delayMs) {
            this.detected = detected;
            this.shouldTap = tap;
            this.delayMs = delayMs;
            this.tapX = x;
            this.tapY = y;
            this.planeAngle = plane;
            this.sectorAngle = sector;
            this.sectorHalfWidth = halfWidth;
        }
    }

    private static final Result MISSING = new Result(false, false, 0.5f, 0.5f,
            Double.NaN, Double.NaN, 0, 0);
    private int width, height;
    private int[] pixels;
    private byte[] mask;
    private int[] queue = new int[0];
    private int[] spanStart, spanEnd;
    private int spanCount;
    private static final double[] SECTOR_RADII = {1, .978, 1.022, .95, 1.05, .91, 1.09, .865, 1.135, .75, 1.21};
    private static final int RADII = SECTOR_RADII.length;
    private final int[] sectorPixels = new int[BINS * RADII];
    private boolean abgr;
    private double preparedX, preparedY, preparedRadius;
    private final boolean[] greenBins = new boolean[BINS];
    private final int[] currentGreenRadii = new int[BINS], observedGreenRadii = new int[BINS];
    private double cx, cy, radius, sectorAngle, halfWidth, planeReach;
    private long markerAt;
    private int markerSamples;
    private double markerAngle, markerHalf, markerRate;
    private long lastSearch, lastSeen, previousFrame, lastTap, tapDispatch;
    private final long[] times = new long[7];
    private final double[] planes = new double[times.length];
    private final double[] sectors = new double[times.length];
    private final double[] delays = new double[3];
    private int delaySamples;
    private long plannedDue, plannedThroughFrame;
    private static final long NO_TAP = -1;
    private double pipelineCorrection, fittedRelative, latestResidual;
    private boolean latched;
    private int samples;
    private double previousPlane, previousSector, planeSpeed, sectorSpeed;

    public FlightTracker() { reset(); }

    public void reset() {
        radius = 0;
        markerAt = -1;
        markerSamples = 0;
        samples = 0;
        lastSearch = lastSeen = previousFrame = lastTap = tapDispatch = -1;
        plannedDue = NO_TAP;
        delaySamples = 0;
        pipelineCorrection = 0;
        latched = false;
    }

    /** Preserve the observed motion and the short retry interval when Android declines a gesture. */
    void tapNotDelivered() {
        plannedDue = NO_TAP;
        latched = false;
        tapDispatch = -1;
    }

    /** Invalidate a scheduled pose after its window or dispatch permission changes. */
    void discardTapPrediction() {
        plannedDue = NO_TAP;
    }

    /** Called at actual submission, never when a future tap is merely proposed. */
    void delayedTapDispatched(long actualDispatchMs) {
        recordTap(actualDispatchMs, actualDispatchMs);
    }

    private void recordTap(long frame, long dispatch) {
        plannedDue = NO_TAP;
        latched = true;
        lastTap = frame;
        tapDispatch = dispatch;
    }

    public Result analyze(int[] argb, int width, int height, long frameTimeMs,
                          long dispatchTimeMs, int leadMs) {
        return analyzeFrame(argb, width, height, frameTimeMs, dispatchTimeMs, leadMs, false);
    }

    // Android's little-endian RGBA_8888 words have red in the low byte.
    Result analyzeAbgr(int[] abgr, int width, int height, long frameTimeMs,
                       long dispatchTimeMs, int leadMs) {
        return analyzeFrame(abgr, width, height, frameTimeMs, dispatchTimeMs, leadMs, true);
    }

    private Result analyzeFrame(int[] frame, int width, int height, long frameTimeMs,
                                long dispatchTimeMs, int leadMs, boolean abgr) {
        if (frame == null || width < 96 || height < width || (long) width * height > frame.length) {
            reset();
            return MISSING;
        }
        if (this.width != width || this.height != height) {
            this.width = width;
            this.height = height;
            mask = new byte[width * height];
            preparedRadius = 0;
            spanStart = new int[height * 2];
            spanEnd = new int[height * 2];
            reset();
        }
        pixels = frame;
        this.abgr = abgr;
        try {
            if (lastSeen >= 0 && frameTimeMs - lastSeen > 180) samples = 0;
            if (lastSeen >= 0 && frameTimeMs - lastSeen > 1200) latched = false;
            boolean lost = lastSeen < 0 || frameTimeMs - lastSeen > 220;
            if (lost && (lastSearch < 0 || frameTimeMs - lastSearch > 240)) {
                locateRing();
                lastSearch = frameTimeMs;
            }
            if (radius == 0) return MISSING;
            double plane = findPlane();
            if (Double.isNaN(plane) || !trackSector(plane, frameTimeMs)) {
                plannedDue = NO_TAP;
                return MISSING;
            }
            lastSeen = frameTimeMs;
            long delay = decide(plane, frameTimeMs, dispatchTimeMs, leadMs);
            return new Result(true, delay >= 0, (float) (cx / width), (float) (cy / height),
                    plane, sectorAngle, halfWidth, Math.max(0, delay));
        } finally {
            pixels = null;
        }
    }

    // The neutral track has two concentric boundaries. Fitting both avoids relying on
    // the phone's status-bar height or on the current target's position and length.
    private void locateRing() {
        // A target needs green pixels. Empty loading screens can skip all circle fits.
        int limit = width * height;
        int color = 0;
        while (color < limit && !isGreen(pixels[color])) color++;
        if (color == limit) {
            radius = 0;
            return;
        }
        double best = 0;
        double bestX = width * 0.5, bestY = height * 0.48, bestR = width * 0.36;
        double step = Math.max(2, width * 0.012);
        for (double y = height * 0.36; y <= height * 0.62; y += step) {
            for (double r = width * 0.25; r <= width * 0.418; r += step) {
                double score = ringScore(width * 0.5, y, r, best);
                if (score > best) {
                    best = score;
                    bestY = y;
                    bestR = r;
                }
            }
        }
        double coarseY = bestY, coarseR = bestR;
        double fine = Math.max(1, step / 3);
        for (double x = width * 0.5 - step; x <= width * 0.5 + step; x += fine) {
            for (double y = coarseY - step; y <= coarseY + step; y += fine) {
                for (double r = coarseR - step; r <= coarseR + step; r += fine) {
                    double score = ringScore(x, y, r, best);
                    if (score > best) {
                        best = score;
                        bestX = x;
                        bestY = y;
                        bestR = r;
                    }
                }
            }
        }
        cx = bestX;
        cy = bestY;
        radius = best >= 8 ? bestR : 0;
        if (radius > 0 && (cx != preparedX || cy != preparedY || radius != preparedRadius)) {
            prepareRingPixels();
            preparedX = cx;
            preparedY = cy;
            preparedRadius = radius;
        }
    }

    private double ringScore(double x, double y, double r, double best) {
        if (x - r * 1.22 < 0 || x + r * 1.22 >= width
                || y - r * 1.22 < 0 || y + r * 1.22 >= height) return 0;
        double total = 0;
        // Each remaining pair contributes at most 64. Abandon a candidate as
        // soon as it can no longer beat the best complete score.
        double deficitBudget = (64 - best) * (BINS / 8);
        for (int i = 0; i < BINS; i += 8) {
            double dx = r * COS[i], dy = r * SIN[i];
            int inner = edge(x, y, dx, dy, 0.822);
            int outer = edge(x, y, dx, dy, 1.175);
            int strength = Math.min(64, Math.min(inner, outer));
            total += strength;
            deficitBudget -= 64 - strength;
            if (deficitBudget <= 0) return 0;
        }
        return total / (BINS / 8);
    }

    private int edge(double x, double y, double dx, double dy, double at) {
        int a = luma(sample(x, y, dx, dy, at - 0.036));
        int b = luma(sample(x, y, dx, dy, at + 0.036));
        int line = luma(sample(x, y, dx, dy, at));
        return Math.abs(a - b) + Math.max(0, Math.min(a, b) - line);
    }

    private int sample(double x, double y, double dx, double dy, double factor) {
        return pixels[(int) (y + factor * dy + 0.5) * width + (int) (x + factor * dx + 0.5)];
    }

    private static int luma(int p) {
        return ((p >> 16 & 255) + 2 * (p >> 8 & 255) + (p & 255)) >> 2;
    }

    // White and luma are symmetric in the red and blue channels.
    private static boolean isWhite(int p) {
        if ((p & 255) < 182) return false;
        int r = p >> 16 & 255, g = p >> 8 & 255, b = p & 255;
        int lo = Math.min(r, Math.min(g, b));
        return lo >= 182 && Math.max(r, Math.max(g, b)) - lo < 38;
    }

    private boolean isGreen(int p) {
        int g = p >> 8 & 255;
        if (g <= 115) return false;
        int r = abgr ? p & 255 : p >> 16 & 255;
        int b = abgr ? p >> 16 & 255 : p & 255;
        return g - r >= 38 && g - b >= 48;
    }

    // Cache the annulus as up to two horizontal spans per row. The connected
    // component queue only needs space for pixels in these spans.
    private void prepareRingPixels() {
        int x0 = Math.max(1, (int) (cx - radius * 1.25));
        int x1 = Math.min(width - 2, (int) (cx + radius * 1.25));
        int y0 = Math.max(1, (int) (cy - radius * 1.25));
        int y1 = Math.min(height - 2, (int) (cy + radius * 1.25));
        double rr = radius * radius;
        Arrays.fill(mask, (byte) 0);
        spanCount = 0;
        int area = 0;
        for (int y = y0; y <= y1; y++) {
            double dy2 = (y - cy) * (y - cy);
            if (dy2 >= rr * 1.55) continue;
            double outer = Math.sqrt(rr * 1.55 - dy2);
            int from = Math.max(x0, (int) Math.floor(cx - outer) + 1);
            int end = Math.min(x1 + 1, (int) Math.ceil(cx + outer));
            int row = y * width;
            if (dy2 > rr * 0.55) {
                area += addSpan(row + from, row + end);
            } else {
                double inner = Math.sqrt(rr * 0.55 - dy2);
                area += addSpan(row + from, row + (int) Math.ceil(cx - inner));
                area += addSpan(row + (int) Math.floor(cx + inner) + 1, row + end);
            }
        }
        if (queue.length < area) queue = new int[area];

        for (int i = 0; i < BINS; i++) {
            double dx = radius * COS[i], dy = radius * SIN[i];
            for (int j = 0; j < RADII; j++) {
                sectorPixels[i * RADII + j] = ringPixel(dx, dy, SECTOR_RADII[j]);
            }
        }
    }

    private int ringPixel(double dx, double dy, double scale) {
        return (int) (cy + dy * scale + 0.5) * width + (int) (cx + dx * scale + 0.5);
    }

    private int addSpan(int from, int end) {
        if (from >= end) return 0;
        spanStart[spanCount] = from;
        spanEnd[spanCount++] = end;
        Arrays.fill(mask, from, end, (byte) 1);
        return end - from;
    }

    private double findPlane() {
        double rr = radius * radius;
        double best = 0.63;
        double angle = Double.NaN;
        for (int span = 0; span < spanCount; span++) {
            for (int p = spanStart[span]; p < spanEnd[span]; p++) {
                // 0 = outside, 1 = eligible, 2 = visited white. A flood visits its
                // whole component, so the ordered scan can restore its marks as it
                // passes them. All spans are ready for the next frame at loop end.
                if (mask[p] == 2) {
                    mask[p] = 1;
                    continue;
                }
                if (!isWhite(pixels[p])) continue;
                int count = 1;
                queue[0] = p;
                mask[p] = 2;
                long sumX = 0, sumY = 0;
                for (int i = 0; i < count; i++) {
                    int q = queue[i];
                    sumX += q % width;
                    sumY += q / width;
                    count = visit(q - 1, count);
                    count = visit(q + 1, count);
                    count = visit(q - width, count);
                    count = visit(q + width, count);
                }
                mask[p] = 1;
                if (count < Math.max(32, rr * 0.0055) || count > rr * 0.046) continue;
                double px = (double) sumX / count, py = (double) sumY / count;
                double dx = px - cx, dy = py - cy;
                double dist = Math.hypot(dx, dy);
                if (Math.abs(dist / radius - 1) > 0.105) continue;
                double scale = Math.sqrt(count / 0.025);
                // The camera and track can be pale enough to pass isWhite().
                // Fit the silhouette to this particular connected component.
                for (int j = 0; j < count; j++) mask[queue[j]] = 3;
                double shape = planeShape(px, py, dx / dist, dy / dist, scale);
                if (shape < 0.73) {
                    shape = Math.max(shape, orientedShape(px, py, count, scale) - 0.08);
                }
                for (int j = 0; j < count; j++) mask[queue[j]] = 2;
                mask[p] = 1;
                double score = shape - 0.7 * Math.abs(dist / radius - 1);
                if (count < rr * 0.010) score -= 0.035;
                if (score > best) {
                    best = score;
                    angle = Math.atan2(dy, dx);
                    planeReach = Math.min(0.24, 0.18 * scale / radius + STEP);
                }
            }
        }
        return angle;
    }

    private int visit(int p, int count) {
        if (mask[p] == 1 && isWhite(pixels[p])) {
            mask[p] = 2;
            queue[count++] = p;
        }
        return count;
    }

    // The nose may lag the tangent while the sprite turns. The third central
    // moment of a triangular component points to its three possible vertex
    // directions. Validate those against the notched wings, using a stricter
    // threshold for this orientation-independent match.
    private double orientedShape(double x, double y, int count, double scale) {
        double real = 0, imaginary = 0, spread = 0;
        for (int i = 0; i < count; i++) {
            int p = queue[i];
            double dx = p % width - x, dy = p / width - y;
            double xx = dx * dx, yy = dy * dy;
            real += dx * (xx - 3 * yy);
            imaginary += dy * (3 * xx - yy);
            spread += xx + yy;
        }
        if (Math.hypot(real, imaginary) < 0.43 * spread * Math.sqrt(spread / count)) return 0;
        double angle = Math.atan2(imaginary, real) / 3;
        double best = 0;
        for (int i = 0; i < 3; i++, angle += TURN / 3) {
            double match = planeShape(x, y, -Math.sin(angle), Math.cos(angle), scale);
            best = Math.max(best, match);
        }
        return best;
    }

    // Compare the neutral pixels with a rotating dart silhouette in both tangential
    // orientations. The two rear wings and their notch distinguish it from toolbar icons.
    private double planeShape(double x, double y, double rx, double ry, double scale) {
        int unionA = 0, matchA = 0, unionB = 0, matchB = 0;
        for (int u = -7; u <= 7; u++) {
            double radial = u * 0.021;
            double side = Math.abs(radial);
            double back = -0.023 - 0.57 * side, nose = 0.153 - 1.85 * side;
            for (int v = -8; v <= 8; v++) {
                double along = v * 0.021;
                boolean a = along >= back && along <= nose;
                boolean b = -along >= back && -along <= nose;
                int sx = (int) (x + (rx * radial + ry * along) * scale + 0.5);
                int sy = (int) (y + (ry * radial - rx * along) * scale + 0.5);
                boolean white = sx >= 0 && sx < width && sy >= 0 && sy < height
                        && mask[sy * width + sx] == 3;
                if (a || white) unionA++;
                if (a && white) matchA++;
                if (b || white) unionB++;
                if (b && white) matchB++;
            }
        }
        return Math.max((double) matchA / unionA, (double) matchB / unionB);
    }

    private boolean findSector(double plane) {
        for (int i = 0; i < BINS; i++) {
            int base = i * RADII;
            int radii = 0;
            for (int j = 0; j < RADII - 2; j++) {
                if (isGreen(pixels[sectorPixels[base + j]])) radii |= 1 << j;
            }
            currentGreenRadii[i] = radii;
            // A green camera background extending on both sides is not a track marker.
            greenBins[i] = (radii & (radii - 1)) != 0 && !(isGreen(pixels[sectorPixels[base + RADII - 2]])
                    && isGreen(pixels[sectorPixels[base + RADII - 1]]));
        }
        int anchor = -1;
        for (int i = 0; i < BINS; i++) {
            if (greenBins[i]) { anchor = i; break; }
        }
        if (anchor < 0) return false;
        int gap = 0;
        for (int n = 1; n <= BINS; n++) {
            int i = (anchor + n) % BINS;
            if (!greenBins[i]) { gap++; continue; }
            // A white plane obscures green at its current angle. Only bridge sizeable
            // gaps there; never join disconnected green background objects arbitrarily.
            boolean behindPlane = gap <= 10
                    && Math.abs(wrap((i - (gap + 1) * 0.5) * STEP - plane)) < 0.16;
            if (gap <= 2 || behindPlane) {
                for (int j = 1; j <= gap; j++) greenBins[(i - j + BINS) % BINS] = true;
            }
            gap = 0;
        }
        int empty = 0;
        while (empty < BINS && greenBins[empty]) empty++;
        if (empty == BINS) return false;
        int best = 0, end = 0, run = 0;
        for (int n = 1; n <= BINS; n++) {
            int i = (empty + n) % BINS;
            if (greenBins[i]) {
                run++;
                if (run > best) { best = run; end = i; }
            } else {
                run = 0;
            }
        }
        if (best < 5 || best > BINS * 0.72) return false;
        sectorAngle = wrap((end - (best - 1) * 0.5) * STEP);
        halfWidth = best * STEP * 0.5;
        return true;
    }

    private boolean trackSector(double plane, long frame) {
        if (!findSector(plane)) {
            // A remembered marker alone can never authorize a tap.
            markerSamples = 0;
            return false;
        }
        long age = frame - markerAt;
        double expected = wrap(markerAngle + markerRate * age);
        double shift = Math.abs(wrap(sectorAngle - expected));
        // Remember independently observed geometry. The airplane can cover an
        // endpoint or split a short marker. Only restore the missing part if it
        // fits behind this frame's measured airplane and the rest is still green.
        if (markerSamples >= 3 && samples >= 3 && age >= 0 && age <= 80
                && Math.abs(markerRate) <= .006 && (lastTap < 0 || frame - lastTap > 125)
                && Math.abs(wrap(plane - expected)) <= markerHalf + planeReach
                && halfWidth + STEP < markerHalf && shift + halfWidth <= markerHalf + 2 * STEP
                && missingOnlyBehindPlane(plane, expected)) {
            sectorAngle = expected;
            halfWidth = markerHalf;
            // Do not timestamp an inferred sector. Only pixels extend its lifetime.
            return true;
        }
        boolean sameMarker = markerAt >= 0 && age >= 0 && age <= 120
                && shift <= 0.06 + age * .007 && Math.abs(halfWidth - markerHalf) < 0.10;
        if (age > 0 && sameMarker) {
            double rate = wrap(sectorAngle - markerAngle) / age;
            markerRate += .35 * (rate - markerRate);
        } else if (!sameMarker) {
            markerRate = 0;
        }
        markerSamples = sameMarker ? Math.min(4, markerSamples + (age > 0 ? 1 : 0)) : 1;
        markerAt = frame;
        markerAngle = sectorAngle;
        markerHalf = halfWidth;
        System.arraycopy(currentGreenRadii, 0, observedGreenRadii, 0, BINS);
        return true;
    }

    private boolean missingOnlyBehindPlane(double plane, double expected) {
        int movedBins = (int) Math.round(wrap(expected - markerAngle) / STEP);
        for (int i = 0; i < BINS; i++) {
            if (Math.abs(wrap(i * STEP - expected)) >= markerHalf - STEP) continue;
            int old = (i - movedBins + BINS) % BINS;
            // Use radius samples that were green across neighboring rays as well.
            // A new marker can be shorter even at the exact same angle; missing
            // green must now contain the white paper or its antialiased outline.
            int missing = observedGreenRadii[old] & observedGreenRadii[(old + 1) % BINS]
                    & observedGreenRadii[(old + BINS - 1) % BINS] & ~currentGreenRadii[i];
            if (missing == 0) continue;
            if (Math.abs(wrap(i * STEP - plane)) > planeReach) return false;
            while (missing != 0) {
                int radial = Integer.numberOfTrailingZeros(missing);
                int p = sectorPixels[i * RADII + radial];
                if (!isWhite(pixels[p]) && !isWhite(pixels[p - 2]) && !isWhite(pixels[p + 2])
                        && !isWhite(pixels[p - width * 2]) && !isWhite(pixels[p + width * 2])) return false;
                missing &= missing - 1;
            }
        }
        return true;
    }

    private long decide(double plane, long frame, long dispatch, int leadMs) {
        long dt = frame - previousFrame;
        if (samples > 0 && dt <= 0) return NO_TAP;
        boolean restart = samples == 0 || dt > 120;
        double targetStep = wrap(sectorAngle - previousSector);
        double planeStep = wrap(plane - previousPlane);
        boolean relocated = !restart && Math.abs(wrap(targetStep - sectorSpeed * dt))
                > Math.max(0.18, 0.045 + dt * 0.009);
        // Capture can repeat a display frame with a fresh timestamp. Keep the first
        // timestamp for a pose and wait for an actual game update before predicting.
        if (!restart && Math.abs(planeStep) < 0.005 && Math.abs(targetStep) < 0.015) {
            // On a high-refresh display the compositor can report the same game
            // pose several times. A corroborating copy keeps the original deadline.
            // It can never create a new forecast or extend an old one.
            if (plannedDue >= 0 && frame <= plannedThroughFrame
                    && dispatch >= frame && dispatch - frame <= 95 && dispatch <= plannedDue + 2) {
                if (dispatch < plannedDue) return plannedDue - dispatch;
                recordTap(frame, dispatch);
                return 0;
            }
            plannedDue = NO_TAP;
            return NO_TAP;
        }
        plannedDue = NO_TAP;
        if (relocated) {
            if (latched && Math.abs(targetStep) > 0.50) observeTouchDelay(frame, dt);
            latched = false;
        }
        if (restart || relocated || Math.abs(planeStep) > 0.09 + dt * 0.050) {
            samples = 0;
            planeSpeed = sectorSpeed = 0;
        }
        double unwrappedPlane = samples == 0 ? plane : planes[samples - 1] + planeStep;
        double unwrappedSector = samples == 0 ? sectorAngle : sectors[samples - 1] + targetStep;
        appendPose(frame, unwrappedPlane, unwrappedSector);
        previousPlane = plane;
        previousSector = sectorAngle;
        previousFrame = frame;
        double relative = wrap(plane - sectorAngle);
        if (Math.abs(relative) > halfWidth + 0.075 && frame - lastTap >= 80) latched = false;
        long age = dispatch - frame;
        if (samples < 3 || latched || age < 0 || age > 95 || (lastTap >= 0 && frame - lastTap < 70)) {
            return NO_TAP;
        }

        if (Math.abs(planes[samples - 1] - planes[0]) < 0.018
                && Math.abs(planes[samples - 1] - planes[samples - 2]) < 0.010) return NO_TAP;
        double speed = planeSpeed - sectorSpeed;
        long span = frame - times[0];
        double halfPassMs = Math.abs(speed) < .0001 ? Double.POSITIVE_INFINITY : halfWidth / Math.abs(speed);
        boolean shortPass = halfWidth < Math.toRadians(22) && halfPassMs < 85;
        // A wide-round score may take several display frames to redraw. That
        // observed turnaround is not all touch latency, so it must not advance
        // a short crossing by an entire hit window. The manual lead stays intact.
        double extra = shortPass ? Math.min(pipelineCorrection, halfPassMs * .10) : pipelineCorrection;
        double lookAhead = age + Math.max(0, Math.min(120, leadMs)) + extra;
        // Never extrapolate far beyond the history supporting the speed estimate.
        if (span < 22 || lookAhead > span * 1.6 + 22
                || latestResidual > Math.max(0.055, Math.min(halfWidth * 0.36, Math.abs(speed) * 14))) {
            return NO_TAP;
        }
        double predicted = wrap(fittedRelative + speed * lookAhead);
        // For a wide arc, use its middle. For a small one, keep a larger fraction
        // open so a fast plane at a low frame rate can still be observed in time.
        double safeWidth = Math.min(halfWidth * 0.55, Math.max(0.10, halfWidth * 0.40));
        double passedCenter = predicted * Math.signum(speed);
        double immediateWidth = shortPass ? Math.min(safeWidth, Math.max(.012, halfWidth * .10)) : safeWidth;
        if (Math.abs(predicted) <= immediateWidth && passedCenter <= Math.max(0.035, safeWidth * 0.55)) {
            recordTap(frame, dispatch);
            return 0;
        }
        if (samples < 4) return NO_TAP;

        double cadence = (double) span / (samples - 1);
        double travelPerFrame = Math.abs(speed) * cadence;
        // Remove the rounded tip at either end. Several genuinely different poses
        // can prove continuous overlap when the plane and marker travel together.
        double interior = halfWidth - Math.min(0.15, halfWidth * 0.34);
        if (travelPerFrame < 0.055 && Math.abs(predicted) < interior
                && Math.abs(planes[samples - 1] - planes[samples - 3]) > 0.035) {
            boolean inside = true;
            for (int i = samples - 3; i < samples; i++) {
                if (Math.abs(wrap(planes[i] - sectors[i])) >= interior) inside = false;
            }
            if (inside) {
                recordTap(frame, dispatch);
                return 0;
            }
        }
        if (!shortPass && travelPerFrame <= safeWidth * 1.55) return NO_TAP;

        // A narrow window may fall between the same two samples on *every* lap.
        // Schedule only along a recently consistent inbound trajectory, before the
        // next distinct frame, with room for angular error on both sides.
        double maxDelay = Math.min(50, cadence - 2);
        double desired = -passedCenter / Math.abs(speed);
        long delay = passedCenter < 0 ? Math.round(Math.min(desired, maxDelay)) : 0;
        // When the next frame should be closer to the middle than an early
        // clipped plan, use that new observation instead of tapping at the edge.
        if (shortPass && desired > maxDelay
                && (desired >= cadence || desired - maxDelay > cadence - desired + 1)) {
            return NO_TAP;
        }
        double horizon = lookAhead + delay;
        if (delay < 0 || horizon > span * 1.6 + 22) return NO_TAP;
        double error = modelError(speed, horizon);
        if (Math.abs(predicted + speed * delay) + error > interior) return NO_TAP;
        if (delay == 0) {
            recordTap(frame, dispatch);
        } else {
            plannedDue = dispatch + delay;
            plannedThroughFrame = frame + Math.round(cadence);
        }
        return delay;
    }

    private double modelError(double speed, double horizon) {
        // Reject accelerating/reversing or irregular input where the newest
        // three intervals disagree with the line fitted over the whole window.
        double maxError = 0;
        for (int i = samples - 3; i < samples; i++) {
            long dt = times[i] - times[i - 1];
            double step = (planes[i] - planes[i - 1]) - (sectors[i] - sectors[i - 1]);
            double residual = Math.abs(step - speed * dt);
            double projected = Math.max(0, residual - STEP) * horizon / dt;
            maxError = Math.max(maxError, projected);
        }
        return Math.max(STEP, latestResidual) + maxError;
    }

    // A line fitted across distinct poses smooths the sequence of short/long capture
    // intervals without treating a single timestamp as proof of sudden acceleration.
    private void appendPose(long frame, double plane, double sector) {
        int drop = samples == times.length ? 1 : 0;
        // Preserve four distinct poses at 15–30 Hz. A fixed 105 ms window alone
        // would retain only two poses at 15 Hz and permanently disable decisions.
        while (drop < samples - 3 && frame - times[drop] > 105) drop++;
        if (drop > 0) {
            samples -= drop;
            System.arraycopy(times, drop, times, 0, samples);
            System.arraycopy(planes, drop, planes, 0, samples);
            System.arraycopy(sectors, drop, sectors, 0, samples);
        }
        times[samples] = frame;
        planes[samples] = plane;
        sectors[samples] = sector;
        samples++;
        if (samples < 2) return;
        double meanTime = 0, meanPlane = 0, meanSector = 0;
        for (int i = 0; i < samples; i++) {
            meanTime += times[i] - frame;
            meanPlane += planes[i];
            meanSector += sectors[i];
        }
        meanTime /= samples;
        meanPlane /= samples;
        meanSector /= samples;
        double variance = 0, planeCov = 0, sectorCov = 0;
        for (int i = 0; i < samples; i++) {
            double t = (times[i] - frame) - meanTime;
            variance += t * t;
            planeCov += t * (planes[i] - meanPlane);
            sectorCov += t * (sectors[i] - meanSector);
        }
        planeSpeed = planeCov / variance;
        sectorSpeed = sectorCov / variance;
        fittedRelative = (meanPlane - meanSector) - (planeSpeed - sectorSpeed) * meanTime;
        latestResidual = Math.abs((plane - sector) - fittedRelative);
    }

    // A confirmed target jump brackets a game's response to the last submitted tap.
    // Use recent independent observations, not accumulated phase errors. A single
    // unrelated jump or a long capture gap cannot change the compensation.
    private void observeTouchDelay(long frame, long interval) {
        long turnaround = frame - tapDispatch;
        if (tapDispatch < 0 || turnaround < 15 || turnaround > 150 || interval > 98) return;
        double estimate = turnaround - Math.min(13, interval * 0.5);
        delays[delaySamples % delays.length] = estimate;
        delaySamples++;
        if (delaySamples < delays.length) return;
        double a = delays[0], b = delays[1], c = delays[2];
        double median = Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
        double adjustment = Math.max(0, Math.min(45, median - 28));
        pipelineCorrection += 0.5 * (adjustment - pipelineCorrection);
    }

    private static double wrap(double angle) {
        angle %= TURN;
        return angle > Math.PI ? angle - TURN : angle < -Math.PI ? angle + TURN : angle;
    }
}
