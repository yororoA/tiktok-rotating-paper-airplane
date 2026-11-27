package com.paperflight.assist;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.geom.Arc2D;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.File;
import javax.imageio.ImageIO;

/** Exercises camera colors that meet the white threshold on a control-free game board. */
final class Stage13Regression {
    private static final int W = 360, H = 800, CX = 180, CY = 386, R = 129;
    private static final double TARGET = Math.toRadians(48);
    private static final int[] FRAME_INTERVALS = {16, 34, 17, 33};

    static void run(String path) throws Exception {
        BufferedImage plate = syntheticPlate(), sprite = new BufferedImage(122, 126, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = sprite.createGraphics();
        configure(g);
        Path2D outline = outline();
        g.setColor(new Color(54, 53, 47));
        g.setStroke(new BasicStroke(5));
        g.draw(outline);
        g.setColor(new Color(249, 249, 249));
        g.fill(outline);
        g.dispose();
        exercise("Pale track", plate, sprite);
        if (path == null) return;

        BufferedImage reference = new BufferedImage(1080, 2400, BufferedImage.TYPE_INT_RGB);
        g = reference.createGraphics();
        configure(g);
        g.drawImage(ImageIO.read(new File(path)), 0, 0, 1080, 2400, null);
        g.dispose();
        BufferedImage small = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        g = small.createGraphics();
        configure(g);
        g.drawImage(reference, 0, 0, W, H, null);
        g.dispose();
        FlightTracker.Result still = sample(new FlightTracker(), small, 1000);
        System.out.printf("12-point reference: detected=%s, plane %.1f°, sector %.1f° wide%n",
                still.detected, Math.toDegrees(still.planeAngle), Math.toDegrees(2 * still.sectorHalfWidth));

        // Mirror the unobscured half of the actual plane so no editor label rotates with it.
        BufferedImage paper = new BufferedImage(122, 126, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 126; y++) {
            for (int x = 0; x < 122; x++) {
                if (outline.contains(x + .5, y + .5)) {
                    int sourceX = 927 - Math.abs(x - 61);
                    paper.setRGB(x, y, reference.getRGB(sourceX, 1102 + y));
                }
            }
        }
        // The reference is an editor still. Restore the right section of the
        // track from the empty left side at the same radius and height, retaining
        // the brighter camera tint on the right. Repaint the measured rounded arc.
        for (int y = CY - 158; y <= CY + 158; y++) {
            for (int x = CX + 1; x < W; x++) {
                int color = small.getRGB(2 * CX - x, y);
                int offset = (int) Math.round(15. * (x - CX) / R);
                int red = Math.min(255, (color >> 16 & 255) + offset);
                int green = Math.min(255, (color >> 8 & 255) + offset);
                int blue = Math.min(255, (color & 255) + offset);
                small.setRGB(x, y, red << 16 | green << 8 | blue);
            }
        }
        g = small.createGraphics();
        configure(g);
        drawMarker(g);
        g.dispose();
        exercise("Reference camera and paper", small, paper);
        check(still.detected && Math.abs(still.planeAngle - Math.toRadians(2.7)) < .04,
                "the plane in the supplied 12-point screenshot was lost");
        check(Math.abs(still.sectorAngle - TARGET) < .04
                && Math.abs(Math.toDegrees(2 * still.sectorHalfWidth) - 55.5) < 3, "reference sector dimensions");
    }

    private static Path2D outline() {
        Path2D outline = new Path2D.Double();
        outline.moveTo(61, 8);
        outline.lineTo(119, 122);
        outline.lineTo(79, 108);
        outline.lineTo(61, 95);
        outline.lineTo(43, 108);
        outline.lineTo(3, 122);
        outline.closePath();
        return outline;
    }

    private static void configure(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
    }

    private static BufferedImage syntheticPlate() {
        BufferedImage plate = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = plate.createGraphics();
        configure(g);
        g.setPaint(new GradientPaint(0, CY - R, new Color(165, 157, 137),
                W, CY + R, new Color(217, 210, 191)));
        g.fillRect(0, 0, W, H);
        g.setColor(new Color(131, 124, 103));
        g.setStroke(new BasicStroke(46));
        g.drawOval(CX - R, CY - R, R * 2, R * 2);
        g.setPaint(new GradientPaint(0, CY - R, new Color(198, 190, 171),
                W, CY + R, new Color(226, 220, 201)));
        g.setStroke(new BasicStroke(44));
        g.drawOval(CX - R, CY - R, R * 2, R * 2);
        drawMarker(g);
        g.dispose();
        return plate;
    }

    private static void drawMarker(Graphics2D g) {
        // The 36° centerline plus rounded caps produces the measured 55.5° footprint.
        Arc2D arc = new Arc2D.Double(CX - R, CY - R, R * 2, R * 2, -66, 36, Arc2D.OPEN);
        g.setColor(new Color(49, 64, 28));
        g.setStroke(new BasicStroke(46, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(arc);
        g.setColor(new Color(122, 203, 72));
        g.setStroke(new BasicStroke(43, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(arc);
    }

    private static void exercise(String label, BufferedImage plate, BufferedImage sprite) {
        BufferedImage frame = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = frame.createGraphics();
        configure(g);
        for (int direction : new int[]{-1, 1}) {
            FlightTracker tracker = new FlightTracker();
            int recognized = 0, hits = 0, misses = 0;
            long t = 0;
            double speed = direction * Math.toRadians(720) / 1000;
            for (int i = 0; i < 190; i++) {
                t += FRAME_INTERVALS[i % FRAME_INTERVALS.length];
                double angle = .05 + speed * t;
                g.drawImage(plate, 0, 0, null);
                AffineTransform pose = new AffineTransform();
                pose.translate(CX + R * Math.cos(angle), CY + R * Math.sin(angle));
                pose.rotate(angle - .047 + (direction > 0 ? Math.PI : 0));
                pose.scale(1. / 3, 1. / 3);
                pose.translate(-61, -73);
                g.drawImage(sprite, pose, null);
                FlightTracker.Result r = sample(tracker, frame, t);
                if (r.detected) recognized++;
                if (!r.shouldTap) continue;
                if (r.delayMs > 0) tracker.delayedTapDispatched(t + 5 + r.delayMs);
                double atTouch = angle + speed * (33 + r.delayMs) - TARGET;
                if (Math.abs(Math.atan2(Math.sin(atTouch), Math.cos(atTouch))) < Math.toRadians(27.75)) hits++;
                else misses++;
            }
            System.out.printf("%s dir=%d recognized=%d/190 hits=%d misses=%d%n",
                    label, direction, recognized, hits, misses);
            check(recognized >= 140 && hits >= 8 && misses == 0, label + ": missed bright-track passes");
            for (int i = 1; i <= 15; i++) {
                FlightTracker.Result empty = sample(tracker, plate, t + i * 25);
                check(!empty.detected && !empty.shouldTap, "pale track with a marker but no aircraft");
            }
        }
        g.dispose();
    }

    private static FlightTracker.Result sample(FlightTracker tracker, BufferedImage frame, long t) {
        int[] pixels = ((DataBufferInt) frame.getRaster().getDataBuffer()).getData();
        return tracker.analyze(pixels, W, H, t, t + 5, 28);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
