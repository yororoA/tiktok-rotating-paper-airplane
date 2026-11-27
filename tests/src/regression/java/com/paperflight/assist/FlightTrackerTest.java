package com.paperflight.assist;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Arc2D;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/**
 * Host regression suite executed by Gradle check.
 * Set -PreferenceScreenshot=/path/to/original.png to check the original reference frame as well.
 */
public final class FlightTrackerTest {
    private static final int W = 360, H = 800, X = 180, Y = 386, R = 129;
    private static final FlightTracker tracker = new FlightTracker();

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static double delta(double a, double b) {
        return Math.atan2(Math.sin(a - b), Math.cos(a - b));
    }

    private static BufferedImage board(double target, double half, int thickness, int cap) {
        BufferedImage image = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(154, 140, 117));
        g.fillRect(0, 0, W, H);
        g.setColor(new Color(181, 172, 150));
        g.setStroke(new BasicStroke(46));
        g.drawOval(X - R, Y - R, 2 * R, 2 * R);
        g.setColor(new Color(104, 194, 69));
        if (half > 0) {
            g.setStroke(new BasicStroke(thickness, cap, BasicStroke.JOIN_ROUND));
            g.draw(new Arc2D.Double(X - R, Y - R, 2 * R, 2 * R,
                    -Math.toDegrees(target + half), Math.toDegrees(half * 2), Arc2D.OPEN));
        }
        // Bright controls and the bottom effects thumbnail are present in the capture.
        g.setColor(Color.WHITE);
        g.fillOval(318, 305, 23, 23);
        g.fillRect(318, 389, 17, 5);
        g.setColor(new Color(123, 202, 69));
        g.fillRoundRect(45, 638, 55, 50, 10, 10);
        g.dispose();
        return image;
    }

    private static BufferedImage scene(double plane, double target, double half, boolean drawPlane) {
        BufferedImage image = board(target, half, 44, BasicStroke.CAP_ROUND);
        if (drawPlane) drawPlane(image, plane);
        return image;
    }

    private static void drawPlane(BufferedImage image, double plane) {
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        double[][] vertices = {{0, .153}, {.134, -.10}, {0, -.023}, {-.134, -.10}};
        Path2D path = new Path2D.Double();
        double rx = Math.cos(plane), ry = Math.sin(plane);
        for (int i = 0; i < vertices.length; i++) {
            double radial = R * (1 + vertices[i][0]), forward = R * vertices[i][1];
            double x = X + rx * radial + ry * forward;
            double y = Y + ry * radial - rx * forward;
            if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
        }
        path.closePath();
        g.setColor(Color.DARK_GRAY);
        g.setStroke(new BasicStroke(2));
        g.draw(path);
        g.setColor(Color.WHITE);
        g.fill(path);
        g.dispose();
    }

    private static FlightTracker.Result sample(BufferedImage frame, long at, long age, int lead) {
        int[] data = frame.getRGB(0, 0, W, H, null, 0, W);
        return tracker.analyze(data, W, H, at, at + age, lead);
    }

    private static void userScreenshot(String file) throws Exception {
        BufferedImage original = ImageIO.read(new File(file));
        BufferedImage scaled = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(original, 0, 0, W, H, null);
        g.dispose();
        tracker.reset();
        FlightTracker.Result r = sample(scaled, 100, 0, 25);
        check(r.detected, "the screenshot must contain a recognized track, aircraft and green arc");
        check(Math.abs(r.tapX * W - X) < 5 && Math.abs(r.tapY * H - Y) < 5, "screenshot ring center");
        check(Math.abs(delta(r.planeAngle, Math.toRadians(-164))) < .05, "screenshot plane angle");
        check(Math.abs(delta(r.sectorAngle, -Math.PI / 2)) < .06, "screenshot sector angle");
        check(r.sectorHalfWidth > .89 && r.sectorHalfWidth < 1.06, "screenshot sector size");
        check(!sample(scaled, 117, 0, 25).shouldTap, "airplane is outside green in screenshot");
        System.out.printf("Screenshot center (%.1f, %.1f), plane %.1f°, sector %.1f° ± %.1f°%n",
                r.tapX * W, r.tapY * H, Math.toDegrees(r.planeAngle),
                Math.toDegrees(r.sectorAngle), Math.toDegrees(r.sectorHalfWidth));
        turnedReferencePlane(original);
    }

    private static void turnedReferencePlane(BufferedImage original) {
        // Only crop the user-supplied plane. Render the animated fixture locally.
        BufferedImage sprite = new BufferedImage(126, 134, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < sprite.getHeight(); y++) {
            for (int x = 0; x < sprite.getWidth(); x++) {
                int color = original.getRGB((117 + x) * original.getWidth() / 1080,
                        (987 + y) * original.getHeight() / 2400);
                int red = color >>> 16 & 255, green = color >>> 8 & 255, blue = color & 255;
                int hi = Math.max(red, Math.max(green, blue));
                int lo = Math.min(red, Math.min(green, blue));
                if (hi < 105 || (hi - lo < 38 && lo > 125)) sprite.setRGB(x, y, color);
            }
        }
        for (int yaw : new int[]{-24, 20}) {
            tracker.reset();
            long t = 0;
            int hits = 0, recognized = 0;
            for (int i = 0; i < 115; i++) {
                t += new int[]{29, 35, 39, 30, 34}[i % 5];
                double plane = -1.9 + t * .0079 + .015 * Math.sin(t * .023);
                double marker = -.62 + t * .0008;
                BufferedImage image = board(marker, .29, 38, BasicStroke.CAP_ROUND);
                Graphics2D g = image.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.translate(X + R * Math.cos(plane), Y + R * Math.sin(plane));
                g.rotate(plane + Math.toRadians(163.7 + yaw));
                g.scale(.77 / 3, .77 / 3);
                g.drawImage(sprite, -51, -64, null);
                g.dispose();
                FlightTracker.Result r = sample(image, t, 5, 28);
                if (r.detected) recognized++;
                if (!r.shouldTap) continue;
                if (r.delayMs > 0) tracker.delayedTapDispatched(t + 5 + r.delayMs);
                long touch = t + 33 + r.delayMs;
                double touchPlane = -1.9 + touch * .0079 + .015 * Math.sin(touch * .023);
                check(Math.abs(delta(touchPlane, -.62 + touch * .0008)) < .34, "turned sprite missed");
                hits++;
            }
            check(recognized >= 69 && hits >= 2, "lost moving reference sprite with yaw " + yaw);
        }
    }

    private static void movingRounds() {
        tracker.reset();
        int hits = 0;
        long at = 1000;
        double plane = 1, target = -1.5;
        double speed = -0.0042, drift = 0.0008;
        for (int frame = 0; frame < 550 && hits < 12; frame++, at += 17) {
            double half = Math.max(.12, .42 - hits * .025);
            FlightTracker.Result r = sample(scene(plane, target, half, true), at, 10, 24);
            check(r.detected, "lost moving game at frame " + frame);
            if (r.shouldTap) {
                long horizon = 34 + r.delayMs;
                if (r.delayMs > 0) tracker.delayedTapDispatched(at + 10 + r.delayMs);
                double atTouch = delta(plane + speed * horizon, target + drift * horizon);
                check(Math.abs(atTouch) <= half + 0.075, "projected touch outside target: " + atTouch);
                hits++;
                if (hits == 12) break;
                // The effect relocates, accelerates and changes the direction of the target.
                plane += speed * 17;
                target += 1.6 + (hits % 3) * .75;
                speed *= 1.12;
                drift = (hits % 2 == 0 ? 1 : -1) * (.0007 + hits * .00016);
            } else {
                plane += speed * 17;
                target += drift * 17;
            }
        }
        check(hits == 12, "scored only " + hits + " / 12 consecutive rounds");
    }

    private static void jitteredCapture() {
        tracker.reset();
        int desiredHits = 18, hits = 0, duplicates = 0;
        long[] starts = new long[desiredHits + 1];
        double[] targetStarts = new double[starts.length];
        double[] drifts = new double[starts.length];
        double speed = Math.toRadians(850) / 1000;
        targetStarts[0] = -1.7;
        drifts[0] = -.0014;
        long previousSource = -1, pendingUntil = -1, at = 1000;
        int[] cadence = {16, 18, 11, 21, 9, 25, 17, 16};
        int[] renderJitter = {2, 3, 16, 3, 0, 14, 7, 1};
        for (int i = 0; hits < desiredHits && i < 600; i++) {
            at += cadence[i % cadence.length];
            if (at < pendingUntil) continue;
            // A game render, the capture compositor, and touch dispatch run on
            // different clocks. Some captures see the same rendered frame twice.
            long hiddenDelay = hits < 4 ? 5 : 24;
            long source = (at - hiddenDelay - renderJitter[i % renderJitter.length]) / 16 * 16;
            source = Math.max(previousSource, source);
            if (source == previousSource) duplicates++;
            int visible = hits;
            while (visible > 0 && starts[visible] > source) visible--;
            double target = targetStarts[visible] + drifts[visible] * (source - starts[visible]);
            double half = visible < 10 ? .68 : .32;
            long age = 2 + i % 6;
            FlightTracker.Result r = sample(scene(source * speed, target, half, true), at, age, 28);
            check(!r.shouldTap || previousSource != source, "a repeated framebuffer fired a gesture");
            previousSource = source;
            if (!r.shouldTap) continue;
            if (r.delayMs > 0) tracker.delayedTapDispatched(at + age + r.delayMs);
            long touch = at + age + r.delayMs + 18;
            double targetAtTouch = targetStarts[hits] + drifts[hits] * (touch - starts[hits]);
            double error = Math.abs(delta(touch * speed, targetAtTouch));
            check(error < (hits < 10 ? .68 : .32) + .075, "jittered gesture missed by " + error);
            hits++;
            starts[hits] = touch;
            targetStarts[hits] = targetAtTouch + (hits % 2 == 0 ? 2.6 : -1.8);
            drifts[hits] = (hits % 2 == 0 ? 1 : -1) * .0018;
            pendingUntil = touch + 12;
        }
        check(hits == desiredHits && duplicates > 3, "insufficient jittered rounds or repeated frames");
    }

    private static void guards() {
        tracker.reset();
        BufferedImage inside = scene(-.4, -.4, .5, true);
        check(!sample(inside, 100, 0, 25).shouldTap, "single frame should not tap");
        check(!sample(inside, 117, 0, 25).shouldTap, "static game still must not tap");
        inside = scene(-.35, -.4, .5, true);
        check(!sample(inside, 134, 0, 25).shouldTap, "require distinct frames for motion");
        inside = scene(-.30, -.4, .5, true);
        check(sample(inside, 151, 0, 25).shouldTap, "valid moving overlap");
        for (int t = 168; t < 500; t += 17) {
            check(!sample(inside, t, 0, 25).shouldTap, "repeated gesture while overlapping");
        }
        tracker.reset();
        sample(inside, 0, 0, 25);
        sample(scene(-.25, -.4, .5, true), 17, 0, 25);
        check(!sample(scene(-.20, -.4, .5, true), 34, 135, 25).shouldTap, "stale frame should not tap");
        FlightTracker.Result noPlane = sample(scene(0, -.4, .5, false), 51, 0, 25);
        check(!noPlane.detected && !noPlane.shouldTap, "toolbar mistaken for a plane");
        int[] black = new int[W * H];
        check(!tracker.analyze(black, W, H, 1500, 1500, 25).detected, "empty frame detected as game");
    }

    private static void colorOrderAndRestart() {
        FlightTracker argbTracker = new FlightTracker();
        FlightTracker abgrTracker = new FlightTracker();
        for (int i = 0; i < 40; i++) {
            BufferedImage image = scene(-2 + i * .12, -.55 + i * .012, .37, true);
            int[] argb = image.getRGB(0, 0, W, H, null, 0, W);
            int[] abgr = new int[argb.length];
            for (int p = 0; p < argb.length; p++) {
                // Green-to-red differs by 44, which distinguishes the detector's
                // red and blue thresholds. A mistaken channel order loses this arc.
                if ((argb[p] & 0x00ffffff) == 0x68c245) argb[p] = 0xff9bc742;
                int color = argb[p];
                abgr[p] = (color & 0xff00ff00) | ((color & 255) << 16) | ((color >>> 16) & 255);
            }
            if (i == 21) { argbTracker.reset(); abgrTracker.reset(); }
            long t = 1000 + i * 17;
            FlightTracker.Result a = argbTracker.analyze(argb, W, H, t, t + 4, 28);
            FlightTracker.Result b = abgrTracker.analyzeAbgr(abgr, W, H, t, t + 4, 28);
            check(a.detected && b.detected && a.shouldTap == b.shouldTap && a.delayMs == b.delayMs,
                    "native color order detection");
            if (a.delayMs > 0) {
                argbTracker.delayedTapDispatched(t + 4 + a.delayMs);
                abgrTracker.delayedTapDispatched(t + 4 + b.delayMs);
            }
            check(a.tapX == b.tapX && a.tapY == b.tapY && a.sectorAngle == b.sectorAngle
                    && a.sectorHalfWidth == b.sectorHalfWidth && a.planeAngle == b.planeAngle,
                    "native color order changed game geometry");
            if (i == 21) check(!b.shouldTap, "fresh session used stale motion");
        }

        // Re-enter after a resize and a shift in the game's vertical layout.
        BufferedImage small = new BufferedImage(240, 530, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = small.createGraphics();
        g.drawImage(scene(-1, -.55, .37, true), 0, 22, 240, 530, null);
        g.dispose();
        int[] resized = small.getRGB(0, 0, 240, 530, null, 0, 240);
        FlightTracker.Result smallRing = argbTracker.analyze(resized, 240, 530, 2000, 2002, 28);
        check(smallRing.detected && !smallRing.shouldTap && Math.abs(smallRing.tapY * 530 - 278) < 5,
                "first frame after resize must find the new ring");
        argbTracker.reset();
        int[] full = scene(-1, -.55, .37, true).getRGB(0, 0, W, H, null, 0, W);
        FlightTracker.Result restored = argbTracker.analyze(full, W, H, 3000, 3003, 28);
        check(restored.detected && !restored.shouldTap && Math.abs(restored.tapY * H - Y) < 5,
                "original layout should reacquire on first frame of the next session");
    }

    private static void rejectedTapKeepsTrack() {
        tracker.reset();
        sample(scene(-.48, -.4, .5, true), 100, 0, 25);
        sample(scene(-.45, -.4, .5, true), 117, 0, 25);
        check(sample(scene(-.42, -.4, .5, true), 134, 0, 25).shouldTap, "expected a gesture");
        tracker.tapNotDelivered();
        check(!sample(scene(-.39, -.4, .5, true), 151, 0, 25).shouldTap, "immediate retry");
        check(sample(scene(-.36, -.4, .5, true), 209, 0, 25).shouldTap,
                "a declined gesture should preserve motion for the next opportunity");
    }

    private static void narrowTargetsAtLowFrameRates() {
        int delayed = 0;
        for (int hz : new int[]{15, 20, 24, 30}) {
            int framesPerLap = (int) Math.round(360.0 * hz / 850);
            double angularStep = 2 * Math.PI / framesPerLap;
            for (int phase = 0; phase < 8; phase++) {
                tracker.reset();
                double start = angularStep * phase / 8;
                double step = phase % 2 == 0 ? angularStep : -angularStep;
                double speed = step * hz / 1000;
                boolean hit = false;
                for (int i = 0; i < framesPerLap * 3; i++) {
                    long frame = Math.round(i * 1000.0 / hz);
                    double marker = phase % 3 == 0 ? 0 : frame * .0016;
                    double relative = start + i * step;
                    BufferedImage scene = scene(marker + relative, marker, .082, true);
                    FlightTracker.Result result = sample(scene, frame, 5, 24);
                    if (!result.shouldTap) continue;
                    check(result.delayMs <= 50 && result.delayMs < 1000.0 / hz,
                            "scheduled past next sample");
                    check(Math.abs(delta(relative + speed * (29 + result.delayMs), 0)) < .165,
                            "target missed at " + hz + " Hz, phase " + phase);
                    if (result.delayMs > 0) {
                        delayed++;
                        long dispatch = frame + 5;
                        if (result.delayMs > 2) {
                            FlightTracker.Result repeat = sample(scene, frame + 2, 5, 24);
                            check(repeat.shouldTap && repeat.delayMs == result.delayMs - 2,
                                    "repeated pose postponed the same deadline");
                        }
                        tracker.delayedTapDispatched(dispatch + result.delayMs);
                        check(!sample(scene, dispatch + result.delayMs + 1, 0, 24).shouldTap,
                                "scheduled tap was submitted twice");
                    }
                    hit = true;
                    break;
                }
                check(hit, "a fixed phase stalled across laps at " + hz + " Hz, phase " + phase);
            }
        }
        check(delayed > 0, "between-frame target was never exercised");
    }

    private static void invalidateUnsentTap() {
        for (int lost = 0; lost < 2; lost++) {
            tracker.reset();
            boolean tried = false;
            for (int i = 0; i < 32; i++) {
                long frame = i * 50L;
                BufferedImage pose = scene(i * Math.PI / 4, 0, .082, true);
                FlightTracker.Result r = sample(pose, frame, 5, 24);
                if (r.delayMs <= 3) continue;
                if (lost == 0) {
                    tracker.discardTapPrediction();  // Focus or dispatch permission changed.
                } else {
                    check(!sample(scene(0, 0, .082, false), frame + 1, 5, 24).detected,
                            "game left the screen");
                }
                check(!sample(pose, frame + 2, 5, 24).shouldTap, "canceled prediction came back");
                tried = true;
                break;
            }
            check(tried, "cancellation test never received a delayed candidate");
        }
    }

    private static void movingTogether() {
        for (double separation : new double[]{.36, .85}) {
            tracker.reset();
            int count = 0;
            for (int i = 0; i < 24; i++) {
                double marker = i * .10;
                FlightTracker.Result r = sample(scene(marker + separation, marker, .43, true),
                        100 + i * 33L, 3, 24);
                if (r.shouldTap) count++;
            }
            check(count == (separation < .43 ? 1 : 0),
                    "matched speeds must tap once only during confirmed overlap");
        }
    }

    private static void wideToNarrowPass() {
        int[] cadence = {28, 36, 41, 29, 31, 30, 39, 27};
        for (int seed = 0; seed < 4; seed++) {
            tracker.reset();
            long t = 0, redrawAt = -1, stageStart = 0, blockedUntil = -1;
            double markerStart = 0, planeStart = -1.5 + seed * .12;
            double drift = .0004, rate = .0029;
            int score = 0, attempts = 0, hits = 0;
            for (int i = 0; i < 430 && hits < 8; i++) {
                t += cadence[(i + seed) % cadence.length];
                if (t < blockedUntil) continue;
                if (redrawAt >= 0 && t >= redrawAt) {
                    planeStart += rate * (redrawAt - stageStart);
                    markerStart += drift * (redrawAt - stageStart) + 1.6 + (score % 3) * .47;
                    stageStart = redrawAt;
                    redrawAt = -1;
                    if (++score == 5) {
                        rate = Math.toRadians(420) / 1000;
                        drift = Math.toRadians(36) / 1000;
                    }
                }
                double half = Math.toRadians(score < 5 ? 38 : 10);
                double plane = planeStart + rate * (t - stageStart) + .012 * Math.sin(t * .018);
                double target = markerStart + drift * (t - stageStart);
                BufferedImage frame = board(target, half, 42, BasicStroke.CAP_BUTT);
                drawPlane(frame, plane);
                FlightTracker.Result r = sample(frame, t, 3, 28);
                if (!r.shouldTap) continue;
                long dispatch = t + 3 + r.delayMs;
                if (r.delayMs > 0) tracker.delayedTapDispatched(dispatch);
                long touch = dispatch + (score < 5 ? 26 : 9);
                blockedUntil = touch + 5;
                double atTouch = planeStart + rate * (touch - stageStart) + .012 * Math.sin(touch * .018);
                boolean landed = Math.abs(delta(atTouch, markerStart + drift * (touch - stageStart))) <= half;
                if (score >= 5) {
                    attempts++;
                    if (landed) hits++;
                }
                if (landed && redrawAt < 0) redrawAt = touch + (score < 5 ? 57 : 16);
            }
            check(hits == 8 && attempts <= 10, "wide-round repaint delay stalled narrow play");
        }
    }

    private static void thinGreenAndDisappearance() {
        tracker.reset();
        int hits = 0;
        for (int i = 0; i < 150; i++) {
            long t = i * 32L;
            double target = -1.3 + t * .00027, plane = target - 1.3 + t * .0048;
            BufferedImage image = board(target, .075, 10, BasicStroke.CAP_ROUND);
            drawPlane(image, plane);
            FlightTracker.Result r = sample(image, t, 5, 28);
            if (!r.shouldTap) continue;
            if (r.delayMs > 0) tracker.delayedTapDispatched(t + 5 + r.delayMs);
            check(Math.abs(delta(plane + (33 + r.delayMs) * .0048, target)) < .114,
                    "thin moving marker missed");
            hits++;
        }
        check(hits >= 2, "airplane repeatedly crossed a thin green marker without a tap");

        tracker.reset();
        for (int i = 0; i < 12; i++) {
            double plane = (i * 17 - 95) * Math.toRadians(420) / 1000;
            // Remove the entire marker exactly as the plane reaches its angle.
            // The last known marker is recent, and angular coincidence is real.
            BufferedImage image = board(0, i < 5 ? Math.toRadians(8) : 0, 35, BasicStroke.CAP_BUTT);
            drawPlane(image, plane);
            FlightTracker.Result r = sample(image, 1000 + i * 17L, 1, 10);
            if (i >= 5) check(!r.detected && !r.shouldTap, "vanished marker generated a tap");
        }
    }

    public static void main(String[] args) throws Exception {
        FramePixelsRegression.run();
        TrackingStatsRegression.run();
        if (args.length > 0) userScreenshot(args[0]);
        Stage13Regression.run(System.getProperty("stage13Screenshot"));
        wideToNarrowPass();
        thinGreenAndDisappearance();
        colorOrderAndRestart();
        rejectedTapKeepsTrack();
        narrowTargetsAtLowFrameRates();
        invalidateUnsentTap();
        movingTogether();
        movingRounds();
        jitteredCapture();
        guards();
        System.out.println("Passed 32 low-frame-rate phases, 12 accelerating rounds, 18 jittered rounds and gesture guards.");
    }
}
