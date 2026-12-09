/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.qa;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import android.widget.Button;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * End-to-end instrumentation verification inside the minified `qaMinified` APK.
 * Exercises non-exported internal QA activity, explicit local ZIP project import & launch,
 * real Chaquopy 3.11 + AdvancedCapabilityBridge execution under R8, Stop / no late input,
 * and Simple playback without permission shortcuts.
 */
@RunWith(AndroidJUnit4.class)
public class AdvancedMinifiedQaInstrumentationTest {

    private interface StatusCheck {
        boolean matches(String status);
    }

    @Test
    public void minifiedBuildRunsRealProjectBridgeStopAndSimpleWithoutShortcuts() throws Exception {
        Context targetContext = ApplicationProvider.getApplicationContext();
        ComponentName component = new ComponentName(
                targetContext.getPackageName(),
                "io.github.vibhor1102.macrion.qa.MinifiedAdvancedQaActivity");

        ActivityInfo activityInfo;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activityInfo = targetContext.getPackageManager().getActivityInfo(
                    component, PackageManager.ComponentInfoFlags.of(0L));
        } else {
            activityInfo = getActivityInfoCompat(targetContext.getPackageManager(), component);
        }
        assertFalse("Internal QA entry must not be exported", activityInfo.exported);

        Intent launchIntent = new Intent().setComponent(component);
        ActivityScenario<MinifiedAdvancedQaActivity> scenario = ActivityScenario.launch(launchIntent);
        try {
            try {
                // Accessibility & overlay permissions must already be granted via real OS settings.
                String initialStatus = waitForStatus(
                        scenario,
                        10_000L,
                        status -> status.contains("a11y=true") && status.contains("overlay=true"));
                assertTrue(
                        "Expected real permissions active, got:\n" + initialStatus,
                        initialStatus.contains("a11y=true overlay=true"));

                // Trigger ZIP project import + real MediaProjection consent (tapped externally by user/harness).
                scenario.onActivity(activity ->
                        ((Button) activity.findViewById(MinifiedAdvancedQaActivity.BTN_PROJECT_ID)).performClick());

                // Wait for imported multi-file Chaquopy project to execute set_text, retained capture,
                // batch templates, color match, Latin OCR, frame.save, and target tap.
                String activeStatus = waitForStatus(
                        scenario,
                        35_000L,
                        status -> status.contains("adv=Running(")
                                && status.contains("taps=1 ")
                                && status.contains("textOk=true ")
                                && status.contains("shotOk=true "));
                assertTrue(
                        "Expected verified bridge execution in status:\n" + activeStatus,
                        activeStatus.contains("taps=1 "));

                // Stop active Advanced run and assert clean Stopped transition + no late input.
                scenario.onActivity(activity ->
                        ((Button) activity.findViewById(MinifiedAdvancedQaActivity.BTN_STOP_ID)).performClick());

                String stoppedStatus = waitForStatus(
                        scenario,
                        10_000L,
                        status -> status.contains("adv=Stopped(") && !status.contains("stopMs=null"));
                assertTrue(
                        "Expected Stopped with recorded stopMs, got:\n" + stoppedStatus,
                        stoppedStatus.contains("adv=Stopped("));

                // Observe a post-Stop window to confirm zero late taps occur.
                SystemClock.sleep(1_000L);
                String postStopStatus = readStatus(scenario);
                assertTrue(
                        "Expected tap count to remain 1 after Stop, got:\n" + postStopStatus,
                        postStopStatus.contains("taps=1 "));

                // Launch a normal Simple scenario to confirm DumbEngine / Room / overlays are unaffected.
                scenario.onActivity(activity ->
                        ((Button) activity.findViewById(MinifiedAdvancedQaActivity.BTN_SIMPLE_ID)).performClick());

                String simpleStatus = waitForStatus(
                        scenario,
                        10_000L,
                        status -> status.contains("simpleOk=true") && status.contains("dumbInit=true"));
                assertTrue(
                        "Expected Simple scenario launch unaffected, got:\n" + simpleStatus,
                        simpleStatus.contains("dumbInit=true"));
            } finally {
                scenario.onActivity(activity ->
                        ((Button) activity.findViewById(MinifiedAdvancedQaActivity.BTN_CLEAN_ID)).performClick());
                SystemClock.sleep(800L);
            }
        } finally {
            scenario.close();
        }
    }

    @SuppressWarnings("deprecation")
    private static ActivityInfo getActivityInfoCompat(PackageManager pm, ComponentName component)
            throws PackageManager.NameNotFoundException {
        return pm.getActivityInfo(component, 0);
    }

    private static String readStatus(ActivityScenario<MinifiedAdvancedQaActivity> scenario) {
        final String[] holder = new String[1];
        scenario.onActivity(activity -> {
            TextView tv = activity.findViewById(MinifiedAdvancedQaActivity.STATUS_VIEW_ID);
            holder[0] = tv.getText().toString();
        });
        return holder[0] != null ? holder[0] : "";
    }

    private static String waitForStatus(
            ActivityScenario<MinifiedAdvancedQaActivity> scenario,
            long timeoutMs,
            StatusCheck check) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        String last = "";
        while (SystemClock.uptimeMillis() < deadline) {
            last = readStatus(scenario);
            if (check.matches(last)) {
                return last;
            }
            SystemClock.sleep(150L);
        }
        throw new AssertionError("Timed out after " + timeoutMs + "ms waiting for status condition. Last status:\n" + last);
    }
}
