package com.ai.playback.sample.test;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/** Grants the generated fixture exactly as a document picker grants a readable content Uri. */
public final class FixturePickerActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setResult(RESULT_OK, new Intent().setData(Uri.parse("content://com.ai.playback.sample.test.fixture/fixture.mp4"))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        finish();
    }
}
