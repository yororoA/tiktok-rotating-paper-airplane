package com.paperflight.assist;

import java.util.Arrays;
import java.util.Locale;

/** One instance per capture service. Only the capture worker updates these counters. */
final class TrackingStats {
    enum TapOutcome {
        ACCEPTED(""), NEW_FRAME("新画面未确认"), REPLACED("新预测已替换"),
        EXPIRED("超过有效时限"), CONTEXT_CHANGED("目标窗口或采集状态变化"), REJECTED("系统拒绝手势"),
        ERROR("系统点击服务异常");

        final String label;
        TapOutcome(String label) { this.label = label; }
    }
    private static final TapOutcome[] OUTCOMES = TapOutcome.values();
    private static final int SECONDS = 5;
    private final Bucket[] buckets = new Bucket[SECONDS];
    private long segmentStartMs = -1;
    private int totalSent;
    private long lastSentMs = -1;
    private long lastWidthMs = -1;
    private double lastWidth;
    private double lastPredictedWidth;

    TrackingStats() {
        for (int i = 0; i < buckets.length; i++) buckets[i] = new Bucket();
    }

    void beginSegment(long nowMs) { segmentStartMs = nowMs; }

    void frame(long nowMs, boolean detected, boolean shouldTap, double halfWidthRadians) {
        Bucket b = bucket(nowMs);
        b.frames++;
        if (detected) {
            b.recognized++;
            lastWidthMs = nowMs;
            lastWidth = halfWidthRadians * 2;
        }
        if (shouldTap) {
            b.eligible++;
            lastPredictedWidth = halfWidthRadians * 2;
        }
    }

    void outcome(long predictionMs, long nowMs, TapOutcome outcome) {
        if (outcome == TapOutcome.ACCEPTED) {
            bucket(nowMs).sent++;
            totalSent++;
            lastSentMs = nowMs;
            return;
        }
        // Tie a skipped gesture to the frame that offered it. Never recreate a
        // bucket that has already aged out or belonged to a previous segment.
        long second = predictionMs / 1000;
        Bucket b = buckets[(int) (second % SECONDS)];
        if (b.second == second) b.notSent[outcome.ordinal()]++;
    }

    private Bucket bucket(long nowMs) {
        long second = nowMs / 1000;
        Bucket b = buckets[(int) (second % SECONDS)];
        if (b.second != second) {
            b.second = second;
            b.frames = b.recognized = b.eligible = b.sent = 0;
            Arrays.fill(b.notSent, 0);
        }
        return b;
    }

    /** Format only when the game leaves the foreground or the capture session ends. */
    String finishSegment(long endMs) {
        if (segmentStartMs < 0) return "";
        long firstSecond = endMs / 1000 - SECONDS + 1;
        long firstMs = Math.max(segmentStartMs, firstSecond * 1000);
        segmentStartMs = -1;
        int frames = 0, recognized = 0, eligible = 0, sent = 0;
        int[] notSent = new int[OUTCOMES.length];
        for (Bucket b : buckets) {
            if (b.second >= 0 && b.second >= firstSecond) {
                frames += b.frames;
                recognized += b.recognized;
                eligible += b.eligible;
                sent += b.sent;
                for (int i = 0; i < notSent.length; i++) notSent[i] += b.notSent[i];
            }
            b.second = -1;
        }
        String width = lastWidthMs >= 0 && lastWidthMs >= firstMs
                ? Math.round(Math.toDegrees(lastWidth)) + "°" : "未识别";
        lastWidthMs = -1;
        String lastTap = lastSentMs < 0 ? "尚无点击"
                : String.format(Locale.ROOT, "%.1f 秒", (endMs - lastSentMs) / 1000.0);
        String report = String.format(Locale.ROOT,
                "本次启动以来\n系统累计接收点击　%d 次\n距上次接收点击　%s\n\n"
                        + "本段采样结束前 %.1f 秒\n分析画面　%d 帧\n同时识别到飞机和绿区　%d 帧\n"
                        + "预测可以点击　%d 帧\n窗口内系统接收点击　%d 次\n最后识别的绿区宽度　%s",
                totalSent, lastTap, (endMs - firstMs) / 1000.0, frames, recognized, eligible, sent, width);
        if (eligible == 0) return report;
        StringBuilder details = new StringBuilder(report);
        details.append("\n最后一次预测时的绿区宽度　").append(Math.round(Math.toDegrees(lastPredictedWidth))).append('°');
        for (TapOutcome outcome : OUTCOMES) {
            int count = notSent[outcome.ordinal()];
            if (count > 0) details.append("\n未发送 · ").append(outcome.label).append('　').append(count).append(" 帧");
        }
        return details.toString();
    }

    private static final class Bucket {
        long second = -1;
        int frames, recognized, eligible, sent;
        final int[] notSent = new int[OUTCOMES.length];
    }
}
