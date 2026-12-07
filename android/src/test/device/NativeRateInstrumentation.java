package com.ai.playback.ratetest;

import android.app.Instrumentation;
import android.os.Bundle;

/** Self-targeted isolated native test, leaving the user's playback Activity untouched. */
public final class NativeRateInstrumentation extends Instrumentation {
    private boolean loopsOnly;
    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        loopsOnly = arguments != null && "true".equals(arguments.getString("loops_only"));
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        android.app.Activity host = null;
        try {
            host = startActivitySync(new android.content.Intent(getTargetContext(), NativeRateTestActivity.class)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
            int code = NativeRateTest.executeFixture(getTargetContext(), loopsOnly);
            android.app.Activity completedHost = host;
            runOnMainSync(completedHost::finish);
            result.putString("native_result", code == 0 ? "PASS" : "FAIL");
            finish(code == 0 ? -1 : 1, result);
        } catch (Throwable error) {
            if (host != null) {
                android.app.Activity failedHost = host;
                runOnMainSync(failedHost::finish);
            }
            result.putString("failure", error.toString());
            finish(1, result);
        }
    }
}
