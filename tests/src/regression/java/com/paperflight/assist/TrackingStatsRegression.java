package com.paperflight.assist;

final class TrackingStatsRegression {
    static void run() {
        TrackingStats stats = new TrackingStats();
        stats.beginSegment(1000);
        for (int i = 0; i < 88; i++) {
            long at = 1000 + i * 800L;
            stats.frame(at, true, true, Math.toRadians(8));
            stats.outcome(at, at + 1, TrackingStats.TapOutcome.ACCEPTED);
        }
        for (int i = 0; i < 64; i++) {
            stats.frame(75005 + i * 75L, i < 21, false, Math.toRadians(55));
        }
        String report = stats.finishSegment(79800);
        require(report.contains("累计接收点击　88 次"), "older taps missing from session total");
        require(report.contains("距上次接收点击　9.2 秒"), "age of last accepted tap");
        require(report.contains("结束前 4.8 秒") && report.contains("分析画面　64 帧"), "window coverage");
        require(report.contains("同时识别到飞机和绿区　21 帧") && report.contains("110°"), "window recognition");
        require(report.contains("预测可以点击　0 帧") && report.contains("窗口内系统接收点击　0 次"), "expired taps");
        require(stats.finishSegment(81000).isEmpty(), "duplicate finish must preserve the prior report");

        stats.beginSegment(82000);
        stats.frame(82000, true, true, Math.toRadians(18));
        stats.outcome(82000, 82001, TrackingStats.TapOutcome.ACCEPTED);
        report = stats.finishSegment(82200);
        require(report.contains("累计接收点击　89 次") && report.contains("窗口内系统接收点击　1 次"),
                "returning to the game must preserve totals and start a fresh window");

        stats.beginSegment(84000);
        stats.frame(84000, true, false, Math.toRadians(30));
        report = stats.finishSegment(92500);
        require(report.contains("分析画面　0 帧") && report.contains("未识别"), "stale frame shown after a gap");
        require(report.contains("累计接收点击　89 次"), "empty window reset the session total");

        stats = new TrackingStats();
        stats.beginSegment(94000);
        report = stats.finishSegment(94100);
        require(report.contains("累计接收点击　0 次") && report.contains("尚无点击"), "new session inherited taps");

        // A lost opportunity must retain the geometry and second of the
        // prediction even if a wider marker appears before the user returns.
        stats.beginSegment(100200);
        stats.frame(100990, true, true, Math.toRadians(28));
        stats.outcome(100990, 101004, TrackingStats.TapOutcome.NEW_FRAME);
        stats.frame(104899, true, false, Math.toRadians(55.5));
        report = stats.finishSegment(104900);
        require(report.contains("最后一次预测时的绿区宽度　56°") && report.contains("最后识别的绿区宽度　111°"),
                "last prediction must not inherit the last detection width");
        require(report.contains("未发送 · 新画面未确认　1 帧") && !report.contains("系统拒绝手势"),
                "isolated unsent prediction lost its cause");

        stats.beginSegment(110000);
        stats.frame(110995, true, true, .2);
        stats.outcome(110995, 111004, TrackingStats.TapOutcome.CONTEXT_CHANGED);
        for (TrackingStats.TapOutcome outcome : new TrackingStats.TapOutcome[] {
                TrackingStats.TapOutcome.REPLACED, TrackingStats.TapOutcome.REJECTED, TrackingStats.TapOutcome.EXPIRED}) {
            stats.frame(111100, true, true, .2);
            stats.outcome(111100, 111110, outcome);
        }
        report = stats.finishSegment(115100);
        require(report.contains("预测可以点击　3 帧") && !report.contains("目标窗口或采集状态变化")
                        && report.contains("新预测已替换　1 帧") && report.contains("系统拒绝手势　1 帧")
                        && report.contains("超过有效时限　1 帧"), "disposition counted in the wrong proposal window");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
