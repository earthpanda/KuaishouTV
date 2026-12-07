package com.ai.playback.ratetest;

import android.app.Activity;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.TextView;

/** Visible test host: some vendors freeze even instrumented processes without a foreground UI.
 * No production player, Service, system-setting change or speaker output is added by this host.
 */
public final class NativeRateTestActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        TextView status = new TextView(this);
        status.setTextSize(20);
        status.setPadding(48, 80, 48, 48);
        status.setText("播放器自动测试正在运行\n\n正在检查循环与倍速，请暂时保持此页面在前台。\n\n此测试使用静音输出，不展示视频；实际画面会在 JustSoSo 中验证。");
        setContentView(status);
        if (getIntent().getBooleanExtra("run_test", false)) {
            String runId = getIntent().getStringExtra("run_id");
            boolean loopsOnly = getIntent().getBooleanExtra("loops_only", false);
            new Thread(() -> {
                String outcome;
                try {
                    outcome = NativeRateTest.executeFixture(getApplicationContext(), loopsOnly) == 0 ? "PASS" : "FAIL";
                } catch (Throwable error) {
                    outcome = "FAIL " + error;
                }
                String result = "run_id=" + runId + " native_result=" + outcome;
                try (java.io.FileOutputStream out = openFileOutput("test-status.txt", MODE_PRIVATE)) {
                    out.write(result.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } catch (java.io.IOException error) {
                    android.util.Log.e("NativeRateTest", "Cannot write test outcome", error);
                }
                runOnUiThread(() -> status.setText(result + "\n\n自动测试已结束；实际视频画面仍需在 JustSoSo 中验证。"));
            }, "native-playback-test").start();
        } else {
            status.setText("播放器自动测试工具已安装\n\n请从电脑运行测试脚本。此页面不播放视频，实际画面在 JustSoSo 中验证。");
        }
    }
}
