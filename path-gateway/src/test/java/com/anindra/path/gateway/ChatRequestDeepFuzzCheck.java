package com.anindra.path.gateway;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;

/**
 * The long fuzz run. Named without the {@code Test} suffix so the normal build skips it;
 * {@code .github/workflows/fuzz.yml} runs it explicitly for five minutes every night.
 */
class ChatRequestDeepFuzzCheck {

    @FuzzTest(maxDuration = "5m")
    void parserAndTranslatorOnlyRejectWithApiExceptions(FuzzedDataProvider data) {
        ChatRequestFuzzTarget.exercise(data);
    }
}
