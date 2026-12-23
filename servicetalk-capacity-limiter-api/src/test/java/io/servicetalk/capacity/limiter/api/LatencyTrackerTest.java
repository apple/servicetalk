/*
 * Copyright © 2026 Apple Inc. and the ServiceTalk project authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.servicetalk.capacity.limiter.api;

import io.servicetalk.capacity.limiter.api.LatencyTracker.EMA;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;

class LatencyTrackerTest {

    // System.nanoTime() has an arbitrary origin: on Linux it is the time since the machine booted, and it can be
    // negative.
    @ParameterizedTest(name = "{displayName} [{index}] originMinutes={0}")
    @ValueSource(longs = {-100_000, -1, 0, 1, 60, 100_000})
    void steadyLatencyDoesNotDependOnTimeOrigin(long originMinutes) {
        final LatencyTracker plain = new EMA(Duration.ofMinutes(10).toNanos());
        final LatencyTracker calmed = new EMA(Duration.ofMinutes(10).toNanos(),
                new EMA(Duration.ofSeconds(1).toNanos()), GradientCapacityLimiterProfiles.CALMER_RATIO);
        long now = Duration.ofMinutes(originMinutes).toNanos();
        for (int i = 0; i < 100; i++) {
            assertThat(plain.observe(now, 100), closeTo(100, 0.01));
            assertThat(calmed.observe(now, 100), closeTo(100, 0.01));
            now += Duration.ofMillis(100).toNanos();
        }
    }
}
