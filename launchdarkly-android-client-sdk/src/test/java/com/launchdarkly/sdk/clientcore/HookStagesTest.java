package com.launchdarkly.sdk.clientcore;

import static org.junit.Assert.assertEquals;

import com.launchdarkly.sdk.android.LogCaptureRule;

import org.junit.Rule;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The handler path of {@link HookStages}, which the desktop SDK uses for {@code flagConfigurationChanged} and
 * Android does not use yet. The stage paths are covered through Android's {@code HookRunnerTest}.
 */
public class HookStagesTest {
    @Rule
    public LogCaptureRule logging = new LogCaptureRule();

    @Test
    public void runsAHandlerInRegistrationOrderAndLogsAFailureInTheSpecsWording() {
        HookStages<String> stages = new HookStages<>(logging.logger, hook -> hook, Arrays.asList("a", "b", "c"));
        List<String> ran = new ArrayList<>();

        stages.runHandler(stages.snapshot(), "flag data update", "flagConfigurationChanged", hook -> {
            ran.add(hook);
            if (hook.equals("b")) {
                throw new IllegalStateException("boom");
            }
        });

        assertEquals(Arrays.asList("a", "b", "c"), ran);
        logging.assertErrorLogged("During flag data update, handler \"flagConfigurationChanged\" of hook \"b\" "
                + "reported error: java.lang.IllegalStateException: boom");
    }
}
