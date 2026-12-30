package com.limelight.streamhub;

import android.content.Context;
import android.media.MediaFormat;
import com.limelight.nvstream.StreamConfiguration;
import org.robolectric.shadows.ShadowLog;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;
import java.time.Duration;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=28, application=android.app.Application.class)
public class HubSessionDiagnosticsTest {
    @Test public void transportDialogAndHomeUseOnlyTheSameTerminationAndTrace() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        HubSessionDiagnostics.begin(context, "remote", "remote");
        HubStartupTrace trace = new HubStartupTrace(context, android.os.SystemClock.elapsedRealtime());
        HubSessionDiagnostics.phase(context, "first-frame", 800);
        trace.terminated(-1, 280, 0);
        String hint = trace.terminationHint(-1);
        assertTrue(hint.contains("电脑仍有回应") && hint.contains("异地串流中断"));
        assertEquals(hint, HubConnectionFeedback.sessionHint(new JSONObject(HubSessionDiagnostics.read(context))));
        assertTrue(HubSessionDiagnostics.detail(context).contains(hint));
        assertNull(trace.terminationHint(-100));
        HubSessionDiagnostics.begin(context, "remote", "remote");
        assertNull(trace.terminationHint(-1));
    }

    @Test public void hintsSeparateMissingVideoEncodingDecodingAndUnreachableHost() throws Exception {
        JSONObject record = new JSONObject().put("traceId", "here");
        JSONObject end = new JSONObject().put("traceId", "here").put("code", -100);
        record.put("termination", end);
        assertTrue(HubConnectionFeedback.sessionHint(record).contains("没有收到视频数据"));
        end.put("code", -101);
        assertTrue(HubConnectionFeedback.sessionHint(record).contains("完整视频帧"));
        end.put("code", -104);
        assertTrue(HubConnectionFeedback.sessionHint(record).contains("电脑端视频编码"));
        end.put("code", -1).put("heartbeatFailures", 3);
        assertTrue(HubConnectionFeedback.sessionHint(record).contains("连接检查"));
        record.put("mediaEventsMs", new JSONObject().put("decoder-config-failed", 100));
        assertTrue(HubConnectionFeedback.sessionHint(record).contains("解码器"));
    }

    @Test public void localStopTimeoutIsNotReportedAsAnOfflineComputer() throws Exception {
        JSONObject phases = new JSONObject().put("previous-stop-timeout", 5000);
        JSONObject record = new JSONObject().put("phases", phases);
        assertTrue(HubConnectionFeedback.sessionHint(record).contains("本机"));
        phases.put("previous-stop-remote", 120);
        assertTrue(HubConnectionFeedback.sessionHint(record).contains("等待电脑确认"));
    }

    @Test @Config(shadows=com.limelight.shadows.ShadowMoonBridge.class)
    public void requestsKeepBothFrameRatesAndExcludeUnknownLabels() {
        StreamConfiguration config = new StreamConfiguration.Builder().setResolution(1280, 770)
                .setLaunchRefreshRate(60).setRefreshRate(59.94f).setBitrate(18000).build();
        ShadowLog.clear();
        HubSessionDiagnostics.streamConfig("remote", "remote", config, true);
        HubSessionDiagnostics.streamConfig("private-mode", "usb", config, true);
        HubSessionDiagnostics.streamConfig("tablet", "private-route", config, false);
        assertEquals(1, ShadowLog.getLogsForTag("HubConnection").size());
        assertEquals("stream-config mode=remote route=remote width=1280 height=770 launchMilliFps=60000 "
                        + "targetMilliFps=59940 kbps=18000 scale=100 custom=true adaptiveBitrate=false",
                ShadowLog.getLogsForTag("HubConnection").get(0).msg);
    }

    @Test @Config(shadows=com.limelight.shadows.ShadowMoonBridge.class)
    public void reportsTheRequestedModeForEachSessionWithoutChangingBitrate() {
        ShadowLog.clear();
        for (boolean automatic : new boolean[] {true, false}) {
            StreamConfiguration config = new StreamConfiguration.Builder().setBitrate(18000)
                    .setAdaptiveBitrate(automatic).build();
            assertEquals(automatic, config.isAdaptiveBitrateEnabled());
            HubSessionDiagnostics.streamConfig("tablet", "lan", config, false);
        }
        assertEquals(2, ShadowLog.getLogsForTag("HubConnection").size());
        String common = " kbps=18000 scale=100 custom=false adaptiveBitrate=";
        assertTrue(ShadowLog.getLogsForTag("HubConnection").get(0).msg.endsWith(common + "true"));
        assertTrue(ShadowLog.getLogsForTag("HubConnection").get(1).msg.endsWith(common + "false"));
    }

    @Test public void measuredLanMissIsOnlyABreakdownOfRemoteDiscovery() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        for (String route : new String[]{"remote", "lan", "usb"}) {
            for (long wait : new long[]{-1, 0, 211, 501}) {
                HubSessionDiagnostics.begin(context, "remote");
                HubSessionDiagnostics.phase(context, "address-probe-complete", 500);
                HubSessionDiagnostics.route(context, route, wait);
                org.json.JSONArray rows = HubSessionDiagnostics.timeline(context);
                assertTrue(hasTimelineRow(rows, "地址探测", 500));
                assertEquals("remote".equals(route) && wait >= 0 && wait <= 500,
                        hasTimelineRow(rows, "转异地前等待局域网", wait));
            }
        }
    }

    @Test public void hostBreakdownReportsOnlyCompletedIntegerTimingsAndKeepsJobStages() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        HubSessionDiagnostics.begin(context, "tablet", "lan");
        ShadowLog.clear();
        HubSessionDiagnostics.hostStages(context, new JSONObject().put("display", 173));
        HubSessionDiagnostics.hostReadyStages(context, null);
        HubSessionDiagnostics.hostReadyStages(context, new JSONObject().put("host-name", 9)
                .put("display", 900).put("stop-engine", -1).put("virtual-screen", "52")
                .put("virtual-output", 3.7).put("engine-start", 600001).put("serverinfo-200", false)
                .put("capture-ready", "private-message"));
        assertTrue(ShadowLog.getLogsForTag("HubConnection").isEmpty());
        HubSessionDiagnostics.hostReadyStages(context, new JSONObject().put("stop-engine", 0)
                .put("virtual-screen", 131L).put("virtual-output", 18).put("engine-start", 21)
                .put("serverinfo-200", 512).put("capture-ready", 600000));
        JSONObject stages = new JSONObject(HubSessionDiagnostics.read(context)).getJSONObject("hostStagesMs");
        assertEquals(7, stages.length());
        assertEquals(173, stages.getLong("display"));
        String[] keys = {"stop-engine", "virtual-screen", "virtual-output", "engine-start", "serverinfo-200", "capture-ready"};
        int[] millis = {0, 131, 18, 21, 512, 600000};
        assertEquals(keys.length, ShadowLog.getLogsForTag("HubConnection").size());
        for (int i = 0; i < keys.length; i++) {
            assertEquals(millis[i], stages.getLong(keys[i]));
            assertEquals("host-timing stage=" + keys[i] + " elapsedMs=" + millis[i],
                    ShadowLog.getLogsForTag("HubConnection").get(i).msg);
        }
    }

    @Test public void firstHostResponseIsACheckpointAndNeverInferredFromCapture() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        HubSessionDiagnostics.begin(context, "tablet", "lan");
        HubSessionDiagnostics.hostReadyStages(context, new JSONObject()
                .put("serverinfo-200", 13).put("capture-ready", 303));
        org.json.JSONArray timeline = HubSessionDiagnostics.timeline(context);
        assertEquals(2, timeline.length());
        assertTrue(hasTimelineRow(timeline, "捕获就绪", 303));
        JSONObject checkpoint = timeline.getJSONObject(1);
        assertEquals("checkpoint", checkpoint.getString("kind"));
        assertEquals("电脑串流服务首次响应", checkpoint.getString("label"));
        assertEquals(13, checkpoint.getLong("checkpointMs"));
        assertFalse(checkpoint.has("durationMs"));
        HubSessionDiagnostics.begin(context, "tablet", "lan");
        HubSessionDiagnostics.hostReadyStages(context, new JSONObject().put("capture-ready", 79));
        timeline = HubSessionDiagnostics.timeline(context);
        assertEquals(1, timeline.length());
        assertTrue(hasTimelineRow(timeline, "捕获就绪", 79));
    }

    @Test public void decoderCropIsInclusiveAndIncompleteCropsAreUnknown() {
        ShadowLog.clear();
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", 1280, 784);
        HubSessionDiagnostics.decoderSize(format);
        format.setInteger("crop-left", 0);
        HubSessionDiagnostics.decoderSize(format);
        format.setInteger("crop-top", 4);
        format.setInteger("crop-right", 1279);
        format.setInteger("crop-bottom", 773);
        HubSessionDiagnostics.decoderSize(format);
        format.setInteger("crop-bottom", 784);
        HubSessionDiagnostics.decoderSize(format);
        assertEquals(2, ShadowLog.getLogsForTag("HubConnection").size());
        assertEquals("decoder-size width=1280 height=784 visibleWidth=1280 visibleHeight=784",
                ShadowLog.getLogsForTag("HubConnection").get(0).msg);
        assertEquals("decoder-size width=1280 height=784 visibleWidth=1280 visibleHeight=770",
                ShadowLog.getLogsForTag("HubConnection").get(1).msg);
    }

    @Test public void failuresSurviveReconnectAndHistoryRemainsBounded() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        new HubStore(context).put("invitation", "private-binding-fixture");
        for (int i = 0; i < 7; i++) {
            HubSessionDiagnostics.begin(context, "remote", "lan");
            String id = HubSessionDiagnostics.traceId(context);
            assertTrue(HubSessionDiagnostics.terminated(context, id, -1, 10000 + i, 800, 2));
            assertFalse(HubSessionDiagnostics.terminated(context, id, -1, 11000, 900, 3));
        }
        HubSessionDiagnostics.begin(context, "remote", "lan");
        assertFalse(HubSessionDiagnostics.terminated(context, "old-video", -1, 100, -1, 0));
        JSONObject exported = new JSONObject(HubSessionDiagnostics.export(context));
        assertFalse(exported.has("termination"));
        org.json.JSONArray history = exported.getJSONArray("recentFailures");
        assertEquals(5, history.length());
        assertEquals(10002, history.getJSONObject(0).getInt("elapsedMs"));
        assertEquals(2, history.getJSONObject(4).getInt("heartbeatFailures"));
        assertFalse(exported.toString().contains("private-binding-fixture"));
    }

    private static String metric(JSONObject performance,String label) throws Exception {
        org.json.JSONArray rows=performance.getJSONArray("rows");
        for(int i=0;i<rows.length();i++)if(label.equals(rows.getJSONObject(i).getString("label")))return rows.getJSONObject(i).getString("value");
        throw new AssertionError("Missing metric: "+label);
    }
    @Test public void tabletContentIsAnObservationAfterFirstRenderNotAnotherStartupDuration() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        HubSessionDiagnostics.begin(context, "tablet", "lan");
        HubSessionDiagnostics.phase(context, "first-frame", 2199);
        String id = HubSessionDiagnostics.traceId(context);
        assertTrue(HubSessionDiagnostics.mediaEvent(context, id, "tablet-blank", 2205));
        assertTrue(HubSessionDiagnostics.mediaEvent(context, id, "tablet-content", 2581));
        org.json.JSONArray rows = HubSessionDiagnostics.timeline(context);
        assertTrue(hasTimelineEvent(rows, "首帧渲染", 2199));
        assertTrue(hasTimelineEvent(rows, "副屏采样全暗", 2205));
        assertTrue(hasTimelineEvent(rows, "副屏首次检出非黑画面", 2581));
        assertFalse(hasTimelineRow(rows, "副屏首次检出非黑画面", 2581));
        assertEquals(2199, HubSessionDiagnostics.startupCoverage(new JSONObject(
                HubSessionDiagnostics.read(context))).getLong("firstRenderMs"));
        HubSessionDiagnostics.begin(context, "remote", "lan");
        HubSessionDiagnostics.phase(context, "first-frame", 350);
        assertFalse(HubSessionDiagnostics.mediaEvent(context, id, "tablet-content", 2510));
        assertFalse(HubSessionDiagnostics.timeline(context).toString().contains("副屏"));
    }

    @Test public void tabletFpsHistoryKeepsTheConnectedRouteNotTheLatestSetting() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        HubStore store = new HubStore(context);
        store.put("tabletWirelessFps", "90");
        HubSessionDiagnostics.begin(context, "tablet");
        HubSessionDiagnostics.route(context, "remote", 120);
        HubStartupTrace video = new HubStartupTrace(context, 0);
        ShadowSystemClock.advanceBy(Duration.ofSeconds(6));
        video.performance(60, 120, 60, 7, 2, 60, 59, 58, 12, 4, 0, 100);
        store.put("tabletWirelessFps", "60");
        JSONObject summary = HubSessionDiagnostics.performanceSummary(context);
        assertEquals("异地 · 90 FPS", metric(summary, "副屏帧率上限"));
        assertEquals("60.0 FPS", metric(summary, "请求帧率"));
        assertEquals("58.0 FPS", metric(summary, "实际渲染"));
    }

    @Test public void boundedSamplesRetainRealSeparateRatesWithoutBindingSecrets() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        new HubStore(context).put("invitation", "fixture-binding-secret");
        HubSessionDiagnostics.begin(context, "tablet", "usb");
        HubSessionDiagnostics.route(context, "usb", 0);
        HubSessionDiagnostics.phase(context, "host-ready", 1234);
        HubSessionDiagnostics.phase(context, "prepare-job-created", 200);
        HubSessionDiagnostics.phase(context, "serverinfo-200", 10000);
        HubSessionDiagnostics.phase(context, "first-frame", 5432);
        HubSessionDiagnostics.phase(context, "address-probe-complete", 150);
        HubSessionDiagnostics.phase(context, "prepare-job-created", 200);
        HubSessionDiagnostics.phase(context, "media-identity-confirmed", 1400);
        HubSessionDiagnostics.phase(context, "https-ready", 1700);
        HubSessionDiagnostics.hostStages(context, new JSONObject().put("display", 15000).put("capture", 10000));
        HubSessionDiagnostics.hostStages(context, new JSONObject().put("virtual-screen", 15000)
                .put("serverinfo-200", 10000).put("capture-ready", 10000));
        HubSessionDiagnostics.mediaStage(context, "decoder-config", 6400);
        HubSessionDiagnostics.mediaStage(context, "decoder-create", 4);
        HubSessionDiagnostics.mediaStage(context, "decoder-configure", 18);
        HubSessionDiagnostics.mediaStage(context, "decoder-start", 7);
        HubSessionDiagnostics.mediaStage(context, "decoder-output-format", 6300);
        HubSessionDiagnostics.mediaEvent(context, "first-video-packet", 4100);
        HubStartupTrace video = new HubStartupTrace(context, 0);
        for (int i=0; i<70; i++) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(6));
            float rendered = i < 69 ? 35 : 90;
            video.performance(90, 144, 90, 7, 2, 90, 47, rendered, 12, 4, 0, 100);
        }
        String exported = HubSessionDiagnostics.read(context);
        JSONObject value = new JSONObject(exported);
        assertEquals(60, value.getJSONArray("samples").length());
        JSONObject sample = value.getJSONArray("samples").getJSONObject(59);
        assertEquals(144, sample.getInt("panelHz")); assertEquals(47, sample.getInt("receivedFps"));
        assertEquals(90, sample.getInt("renderedFps")); assertEquals(7, sample.getInt("panelModeId"));
        assertEquals(2, sample.getInt("requestedPanelModeId"));
        assertEquals(1234, value.getJSONObject("phases").getLong("host-ready"));
        assertEquals(10000, value.getJSONObject("phases").getLong("serverinfo-200"));
        assertFalse(exported.contains("fixture-binding-secret")); assertFalse(exported.contains("invitation"));
        assertTrue(HubSessionDiagnostics.summary(context).contains("副屏 · 局域网/USB"));
        assertFalse(HubSessionDiagnostics.summary(context).contains("90.0 FPS"));
        JSONObject performance = HubSessionDiagnostics.performanceSummary(context);
        assertEquals("USB · 90 FPS", metric(performance,"副屏帧率上限"));
        assertEquals("35.0 FPS（中位数）", metric(performance,"实际渲染"));
        assertEquals("35.9 FPS", metric(performance,"渲染均值"));
        assertEquals("144.0 Hz", metric(performance,"屏幕刷新率"));
        assertEquals("90.0 Hz", metric(performance,"请求刷新率"));
        assertEquals("35.0–90.0 FPS", metric(performance,"渲染范围"));
        assertEquals("60 个 · 丢帧 0", metric(performance,"采样"));
        String detail = HubSessionDiagnostics.detail(context);
        assertTrue(detail.contains("实际面板 144.0 Hz（mode 7，请求 90.0 Hz · mode 2 · 状态：系统调度"));
        assertTrue(detail.contains("首帧总耗时 5.4 秒"));
        assertTrue(detail.contains("配置虚拟屏模式 15.0 秒")); assertTrue(detail.contains("捕获就绪 10.0 秒"));
        assertTrue(detail.contains("电脑串流服务首次响应（检查阶段 10.0 秒）"));
        assertFalse(detail.contains("首次 serverinfo=200"));
        org.json.JSONArray timeline = HubSessionDiagnostics.timeline(context);
        assertTrue(hasTimelineRow(timeline, "电脑准备", 1034));
        assertTrue(hasTimelineRow(timeline, "首帧总耗时", 5432));
        assertTrue(hasTimelineRow(timeline, "解码器配置", 6400));
        assertTrue(hasTimelineRow(timeline, "创建解码器", 4));
        assertTrue(hasTimelineRow(timeline, "配置解码器", 18));
        assertTrue(hasTimelineRow(timeline, "启动解码器", 7));
        assertTrue(hasTimelineRow(timeline, "等待输出格式", 6300));
        assertTrue(hasTimelineEvent(timeline, "首个视频包", 4100));
        assertTrue(hasTimelineEvent(timeline, "首帧渲染", 5432));
        assertTrue(hasSlowestTimelineRow(timeline, "配置虚拟屏模式", 15000));
        assertFalse(hasSlowestTimelineRow(timeline, "解码器配置", 6400));
        assertFalse(hasSlowestTimelineRow(timeline, "等待输出格式", 6300));
        HubSessionDiagnostics.begin(context, "remote");
        value = new JSONObject(HubSessionDiagnostics.read(context));
        assertEquals(0, value.getJSONArray("samples").length()); assertEquals(0, value.getJSONObject("phases").length());
        assertFalse(HubSessionDiagnostics.performanceSummary(context).getBoolean("available"));
        assertEquals(0, HubSessionDiagnostics.timeline(context).length());
    }

    private static boolean hasTimelineRow(org.json.JSONArray rows, String label, long duration) {
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && label.equals(row.optString("label")) && duration == row.optLong("durationMs", -1)) return true;
        }
        return false;
    }

    private static boolean hasTimelineEvent(org.json.JSONArray rows, String label, long elapsed) {
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && label.equals(row.optString("label")) && elapsed == row.optLong("eventMs", -1)) return true;
        }
        return false;
    }

    private static boolean hasSlowestTimelineRow(org.json.JSONArray rows, String label, long duration) {
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && row.optBoolean("slowest") && label.equals(row.optString("label"))
                    && duration == row.optLong("durationMs", -1)) return true;
        }
        return false;
    }
}
